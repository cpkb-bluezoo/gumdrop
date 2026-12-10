/*
 * AuthFailClosedTest.java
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Messages and DNS answers that must not turn an authentication failure into
 * "nothing to check".
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class AuthFailClosedTest {

    private StubDnsTable dns;
    private final List<String> outcomes = new ArrayList<String>();

    @Before
    public void setUp() {
        dns = new StubDnsTable();
        dns.txt("_dmarc.bank.example", "v=DMARC1; p=reject");
    }

    private String check(String message) throws Exception {
        AuthPipeline pipeline = new AuthPipeline.Builder(dns,
                InetAddress.getByName("192.0.2.1"), "mail.other.example")
                .onDMARC(new DmarcCallback() {
                    @Override
                    public void dmarcResult(DmarcResult result, DmarcPolicy policy,
                                            String domain, AuthVerdict verdict) {
                        outcomes.add(result.name() + " " + verdict.name());
                    }
                })
                .build();
        pipeline.mailFrom(new EmailAddress(null, "a", "other.example", true));
        pipeline.getMessageChannel().write(ByteBuffer.wrap(
                message.getBytes(StandardCharsets.US_ASCII)));
        pipeline.endData();
        assertEquals(1, outcomes.size());
        return outcomes.get(0);
    }

    @Test
    public void aSingleFromIsEvaluated() throws Exception {
        assertEquals("FAIL REJECT", check("From: <x@bank.example>\r\n\r\nhi\r\n"));
    }

    @Test
    public void aSecondFromFieldIsRefused() throws Exception {
        assertEquals("PERMERROR REJECT", check("From: <x@bank.example>\r\n"
                + "From: <x@other.example>\r\n\r\nhi\r\n"));
    }

    @Test
    public void authorsInDifferentDomainsAreRefused() throws Exception {
        assertEquals("PERMERROR REJECT", check(
                "From: <x@other.example>, <x@bank.example>\r\n\r\nhi\r\n"));
    }

    @Test
    public void aFromInsideAPartIsNotTheMessagesFrom() throws Exception {
        assertEquals("FAIL REJECT", check("From: <x@bank.example>\r\n"
                + "MIME-Version: 1.0\r\n"
                + "Content-Type: multipart/mixed; boundary=b\r\n\r\n"
                + "--b\r\nFrom: <y@other.example>\r\n\r\nhi\r\n--b--\r\n"));
    }

    @Test
    public void theOrganisationalPolicyAppliesWhenASubdomainHasNoRecords() throws Exception {
        // the name exists, but has no TXT record
        dns.rcode(DnsType.TXT, "_dmarc.mail.bank.example", 0);
        assertEquals("FAIL REJECT", check("From: <x@mail.bank.example>\r\n\r\nhi\r\n"));
    }

    @Test
    public void aFailedOrganisationalLookupIsATemporaryError() throws Exception {
        dns.fail(DnsType.TXT, "_dmarc.bank.example");
        assertEquals("TEMPERROR NONE", check("From: <x@mail.bank.example>\r\n\r\nhi\r\n"));
    }

    private static byte[] bodyHash(String canonicalisation, String rest) throws Exception {
        DkimMessageParser parser = new DkimMessageParser();
        parser.setMessageHandler(new DmarcMessageHandler(null, null));
        String message = "DKIM-Signature: v=1; a=rsa-sha256; c=relaxed/" + canonicalisation
                + "; d=bank.example; s=k; h=from; bh=AAAA; b=AAAA\r\n" + rest;
        parser.receive(ByteBuffer.wrap(message.getBytes(StandardCharsets.US_ASCII)));
        parser.close();
        return parser.getBodyHash();
    }

    private static byte[] sha256(String text) throws Exception {
        return MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    public void anAbsentBodyHasAHash() throws Exception {
        assertArrayEquals(sha256(""), bodyHash("relaxed", "\r\n"));
        assertArrayEquals(sha256("\r\n"), bodyHash("simple", "\r\n"));
    }

    @Test
    public void aLastLineWithoutAnEndingIsHashed() throws Exception {
        assertArrayEquals(sha256("a\r\nmore\r\n"), bodyHash("relaxed", "\r\na\r\nmore"));
        assertArrayEquals(sha256("a\r\nmore\r\n"), bodyHash("simple", "\r\na\r\nmore"));
    }
}
