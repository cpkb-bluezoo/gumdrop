/*
 * DkimMultipleSignaturesTest.java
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

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.junit.BeforeClass;
import org.junit.Test;

import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;

import static org.junit.Assert.assertEquals;

/**
 * A message may carry several DKIM signatures (RFC 6376 section 4), and any
 * one of them may be the one that holds (RFC 7489 section 4.2).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class DkimMultipleSignaturesTest {

    private static final String FROM = "From: a@example.com\r\n";
    // the simple and relaxed forms of this differ
    private static final String BODY = "one  two\r\n";

    private static KeyPair key;

    @BeforeClass
    public static void makeKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        key = generator.generateKeyPair();
    }

    private static String signature(String domain, String bodyCanon, String hashed)
            throws Exception {
        String bh = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(hashed.getBytes(StandardCharsets.US_ASCII)));
        String line = "DKIM-Signature: v=1; a=rsa-sha256; c=relaxed/" + bodyCanon
                + "; d=" + domain + "; s=k; h=from; bh=" + bh + "; b=";
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key.getPrivate());
        signer.update((DkimValidator.relaxedCanonicalizeHeader(FROM)
                + DkimValidator.canonicalizeSignedHeaderField(line + "\r\n", true))
                .getBytes(StandardCharsets.US_ASCII));
        return line + Base64.getEncoder().encodeToString(signer.sign()) + "\r\n";
    }

    /** What the pipeline concluded, DKIM first and DMARC second. */
    private static List<Object> check(String signatures) throws Exception {
        StubDnsTable dns = new StubDnsTable();
        String record = "v=DKIM1; k=rsa; p="
                + Base64.getEncoder().encodeToString(key.getPublic().getEncoded());
        dns.txt("k._domainkey.example.com", record);
        dns.txt("k._domainkey.other.net", record);
        dns.txt("_dmarc.example.com", "v=DMARC1; p=reject");
        final List<Object> results = new ArrayList<Object>();
        AuthPipeline pipeline = new AuthPipeline.Builder(dns,
                InetAddress.getByName("192.0.2.1"), "helo.other.net")
                .onDKIM(new DkimCallback() {
                    @Override
                    public void dkimResult(DkimResult result, String domain, String selector) {
                        results.add(result);
                        results.add(domain);
                    }
                })
                .onDMARC(new DmarcCallback() {
                    @Override
                    public void dmarcResult(DmarcResult result, DmarcPolicy policy,
                            String domain, AuthVerdict verdict) {
                        results.add(result);
                    }
                })
                .build();
        pipeline.mailFrom(new EmailAddress(null, "s", "other.net", true));
        WritableByteChannel channel = pipeline.getMessageChannel();
        channel.write(ByteBuffer.wrap((signatures + FROM + "\r\n" + BODY)
                .getBytes(StandardCharsets.US_ASCII)));
        pipeline.endData();
        return results;
    }

    @Test
    public void aLaterSignatureCanHoldWhenTheFirstDoesNot() throws Exception {
        List<Object> results = check(signature("example.com", "relaxed", "other\r\n")
                + signature("example.com", "relaxed", "one two\r\n"));
        assertEquals("[pass, example.com, pass]", results.toString().toLowerCase());
    }

    @Test
    public void anAlignedSignatureCountsWhereverItIs() throws Exception {
        // each signature needs the body canonicalised its own way
        List<Object> results = check(signature("other.net", "simple", BODY)
                + signature("example.com", "relaxed", "one two\r\n"));
        assertEquals("[pass, other.net, pass]", results.toString().toLowerCase());
    }

    @Test
    public void nothingPassingIsStillAFailure() throws Exception {
        List<Object> results = check(signature("example.com", "relaxed", "x\r\n")
                + signature("other.net", "relaxed", "one two\r\n"));
        assertEquals("[pass, other.net, fail]", results.toString().toLowerCase());
    }
}
