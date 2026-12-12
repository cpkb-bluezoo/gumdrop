/*
 * DKIMValidatorTest.java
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

import org.junit.Test;
import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import org.bluezoo.gumdrop.mime.ContentDisposition;
import org.bluezoo.gumdrop.mime.ContentID;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.mime.MimeLocator;
import org.bluezoo.gumdrop.mime.MimeParseException;
import org.bluezoo.gumdrop.mime.MimeVersion;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;
import org.bluezoo.gumdrop.mime.rfc5322.MessageHandler;
import org.bluezoo.gumdrop.mime.rfc5322.ObsoleteStructureType;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.client.DnsResolver;

/**
 * Unit tests for {@link DkimValidator} - RFC 6376 section 6 verifier actions.
 *
 * <p>Covers GHSA-w9c7-pj22-vfw7: a DKIM signature whose {@code h=} tag
 * does not cover the {@code From} header must not be reported as PASS,
 * since a PASS is used elsewhere (DmarcValidator) to authenticate the
 * message's From domain.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // exercises the older events, which are deprecated for removal
public class DKIMValidatorTest {

    /** No-op message handler - the test only needs the raw-header capture DkimMessageParser already does. */
    private static class NoopMessageHandler implements MessageHandler {
        @Override public void setLocator(MimeLocator locator) { }
        @Override public void startEntity(String boundary) throws MimeParseException { }
        @Override public void contentType(ContentType ct) throws MimeParseException { }
        @Override public void contentDisposition(ContentDisposition cd) throws MimeParseException { }
        @Override public void contentTransferEncoding(String encoding) throws MimeParseException { }
        @Override public void contentID(ContentID cid) throws MimeParseException { }
        @Override public void contentDescription(String description) throws MimeParseException { }
        @Override public void mimeVersion(MimeVersion version) throws MimeParseException { }
        @Override public void endHeaders() throws MimeParseException { }
        @Override public void bodyContent(ByteBuffer data) throws MimeParseException { }
        @Override public void unexpectedContent(ByteBuffer data) throws MimeParseException { }
        @Override public void endEntity(String boundary) throws MimeParseException { }
        @Override public void header(String name, String value) throws MimeParseException { }
        @Override public void unexpectedHeader(String name, String value) throws MimeParseException { }
        @Override public void dateHeader(String name, OffsetDateTime date) throws MimeParseException { }
        @Override public void addressHeader(String name, List<EmailAddress> addresses) throws MimeParseException { }
        @Override public void messageIDHeader(String name, List<ContentID> contentIDs) throws MimeParseException { }
        @Override public void obsoleteStructure(ObsoleteStructureType type) throws MimeParseException { }
    }

    /** Mock resolver that answers any TXT query with a fixed public-key record, synchronously. */
    private static class MockKeyResolver extends DnsResolver {
        private final String txtRecord;

        MockKeyResolver(String txtRecord) {
            this.txtRecord = txtRecord;
        }

        @Override
        public void queryTXT(String name, DnsQueryCallback callback) {
            DnsResourceRecord rr = DnsResourceRecord.txt(name, 300, txtRecord);
            DnsMessage response = new DnsMessage(1, DnsMessage.FLAG_QR | DnsMessage.FLAG_RD | DnsMessage.FLAG_RA,
                    Collections.emptyList(), Collections.singletonList(rr),
                    Collections.emptyList(), Collections.emptyList());
            callback.onResponse(response);
        }
    }

    /** Builds a raw RFC 5322 message (DKIM-Signature + given headers + body), signs it, and verifies it. */
    private DkimResult verifySignedMessage(List<String> signedHeaderNames) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();

        DkimSigner signer = new DkimSigner(kp.getPrivate(), "example.com", "sel1");
        signer.signedHeaders(signedHeaderNames);

        byte[] body = "Hello world\r\n".getBytes(StandardCharsets.US_ASCII);
        signer.bodyLine(body, 0, body.length);
        signer.endBody();

        List<String> headerLines = new ArrayList<>();
        headerLines.add("From: sender@example.com\r\n");
        headerLines.add("To: recipient@example.com\r\n");
        headerLines.add("Subject: Test\r\n");

        String dkimHeader = signer.sign(headerLines);

        StringBuilder raw = new StringBuilder();
        raw.append(dkimHeader);
        for (String line : headerLines) {
            raw.append(line);
        }
        raw.append("\r\n");
        raw.append(new String(body, StandardCharsets.US_ASCII));

        DkimMessageParser parser = new DkimMessageParser();
        parser.setMessageHandler(new NoopMessageHandler());
        parser.receive(ByteBuffer.wrap(raw.toString().getBytes(StandardCharsets.US_ASCII)));
        parser.close();

        // Build the matching public-key DNS TXT record.
        String p = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        MockKeyResolver resolver = new MockKeyResolver("v=DKIM1; k=rsa; p=" + p);

        DkimValidator validator = new DkimValidator(resolver);
        validator.setMessageParser(parser);
        byte[] bodyHash = parser.getBodyHash();
        if (bodyHash != null) {
            validator.setBodyHash(bodyHash);
        }

        final DkimResult[] result = new DkimResult[1];
        validator.verify(new DkimCallback() {
            @Override
            public void dkimResult(DkimResult r, String signingDomain, String selector) {
                result[0] = r;
            }
        });

        assertNotNull("verify() must call back synchronously in this test setup", result[0]);
        return result[0];
    }

    @Test
    public void testVerifyFailsWhenFromNotInSignedHeaders() throws Exception {
        // A signature that never covers From is cryptographically valid but
        // must not be usable to authenticate the message's From address.
        DkimResult result = verifySignedMessage(Arrays.asList("to", "subject"));
        assertNotEquals("a DKIM signature that does not sign From must not PASS",
                DkimResult.PASS, result);
    }

    /**
     * RFC 8301: rsa-sha1 signatures must not be treated as valid. The
     * verdict is FAIL, reached without fetching the key.
     */
    @Test
    public void testRsaSha1SignatureFailsWithoutKeyLookup() throws Exception {
        String raw = "DKIM-Signature: v=1; a=rsa-sha1; d=example.com; s=sel1;"
                + " c=simple/simple; h=from; bh=AAAAAAAAAAAAAAAAAAAAAAAAAAA=; b=AAAA\r\n"
                + "From: sender@example.com\r\n\r\nHello world\r\n";
        DkimMessageParser parser = new DkimMessageParser();
        parser.setMessageHandler(new NoopMessageHandler());
        parser.receive(ByteBuffer.wrap(raw.getBytes(StandardCharsets.US_ASCII)));
        parser.close();

        final int[] lookups = new int[1];
        DnsResolver resolver = new DnsResolver() {
            @Override
            public void queryTXT(String name, DnsQueryCallback callback) {
                lookups[0]++;
            }
        };
        DkimValidator validator = new DkimValidator(resolver);
        validator.setMessageParser(parser);

        final DkimResult[] result = new DkimResult[1];
        validator.verify(new DkimCallback() {
            @Override
            public void dkimResult(DkimResult r, String signingDomain, String selector) {
                result[0] = r;
            }
        });

        assertEquals(DkimResult.FAIL, result[0]);
        assertEquals("the key must not be fetched for an unacceptable algorithm", 0, lookups[0]);
    }

    @Test
    public void testSignerRefusesRsaSha1() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        DkimSigner signer = new DkimSigner(gen.generateKeyPair().getPrivate(), "example.com", "sel1");
        try {
            signer.algorithm("rsa-sha1");
            fail("signing with SHA-1 must be refused");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void testVerifyPassesWhenFromIsSigned() throws Exception {
        // Sanity/non-regression companion: a normal signature that does
        // cover From must still verify successfully.
        DkimResult result = verifySignedMessage(Arrays.asList("from", "to", "subject"));
        assertEquals(DkimResult.PASS, result);
    }
}
