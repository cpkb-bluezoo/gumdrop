/*
 * SpfLimitsTest.java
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
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;

import static org.junit.Assert.assertEquals;

/**
 * The processing limits and error results of RFC 7208, which a hostile record
 * must not be able to get round.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class SpfLimitsTest {

    private StubDnsTable dns;

    @Before
    public void setUp() {
        dns = new StubDnsTable();
    }

    private SpfResult check(String ip) throws Exception {
        final List<SpfResult> results = new ArrayList<SpfResult>();
        new SpfValidator(dns).check(new EmailAddress(null, "a", "example.com", true),
                InetAddress.getByName(ip), "mail.example.com", new SpfCallback() {
                    @Override
                    public void spfResult(SpfResult result, String explanation) {
                        results.add(result);
                    }
                });
        assertEquals(1, results.size());
        return results.get(0);
    }

    private SpfResult record(String record) throws Exception {
        dns.replaceTxt("example.com", record);
        return check("192.0.2.1");
    }

    @Test
    public void lookupsInIncludedRecordsCountTowardsTheLimit() throws Exception {
        StringBuilder top = new StringBuilder("v=spf1");
        for (int i = 0; i < 4; i++) {
            top.append(" include:i").append(i).append(".example");
            dns.txt("i" + i + ".example", "v=spf1 exists:x.example exists:x.example ?all");
        }
        dns.a("x.example.other", "192.0.2.9");
        dns.a("x.example", "192.0.2.9");
        dns.txt("example.com", top + " +all");
        // exists matches, so use a domain with an address that is not matched
        for (int i = 0; i < 4; i++) {
            dns.replaceTxt("i" + i + ".example", "v=spf1 a:x.example a:x.example ?all");
        }
        assertEquals(SpfResult.PERMERROR, check("192.0.2.1"));
    }

    @Test
    public void voidLookupsAreLimitedAcrossIncludes() throws Exception {
        dns.txt("i.example", "v=spf1 a:n1.example a:n2.example ?all");
        assertEquals(SpfResult.PERMERROR,
                record("v=spf1 include:i.example a:n0.example +all"));
    }

    @Test
    public void anAddressNetworkMustBeAnAddress() throws Exception {
        assertEquals(SpfResult.PERMERROR, record("v=spf1 ip4:localhost +all"));
        assertEquals(SpfResult.PERMERROR, record("v=spf1 ip6:localhost +all"));
        assertEquals(SpfResult.PERMERROR, record("v=spf1 ip4:192.0.2.0/33 +all"));
    }

    @Test
    public void aMisspeltMechanismIsNotIgnored() throws Exception {
        assertEquals(SpfResult.PERMERROR, record("v=spf1 ipv4:192.0.2.1 +all"));
        assertEquals(SpfResult.PERMERROR, record("v=spf1 -al"));
        assertEquals(SpfResult.NEUTRAL, record("v=spf1 unknown=modifier"));
    }

    @Test
    public void namesAreCaseInsensitive() throws Exception {
        assertEquals(SpfResult.FAIL, record("V=SPF1 -ALL"));
        assertEquals(SpfResult.PASS, record("v=spf1 IP4:192.0.2.1 -all"));
        assertEquals(SpfResult.NEUTRAL, record("v=spf1"));
    }

    @Test
    public void aShortPrefixIsForIpv4Only() throws Exception {
        dns.aaaa("example.com", "2001:db8::1");
        dns.txt("example.com", "v=spf1 a/24 -all");
        assertEquals(SpfResult.FAIL, check("2001:db8:ffff::1"));
    }

    @Test
    public void aFailedLookupIsATemporaryError() throws Exception {
        dns.rcode(DnsType.A, "x.example", DnsMessage.RCODE_SERVFAIL);
        assertEquals(SpfResult.TEMPERROR, record("v=spf1 a:x.example +all"));
        dns.rcode(DnsType.TXT, "i.example", DnsMessage.RCODE_SERVFAIL);
        assertEquals(SpfResult.TEMPERROR, record("v=spf1 include:i.example +all"));
    }

    @Test
    public void aRedirectToNothingIsAPermanentError() throws Exception {
        assertEquals(SpfResult.PERMERROR, record("v=spf1 redirect=none.example"));
    }

    @Test
    public void mailExchangersHaveTheirOwnLimit() throws Exception {
        for (int i = 0; i < 11; i++) {
            dns.mx("many.example", 10, "mx" + i + ".example");
        }
        assertEquals(SpfResult.PERMERROR, record("v=spf1 mx:many.example +all"));
        for (int i = 0; i < 6; i++) {
            dns.mx("six.example", 10, "h" + i + ".example");
            dns.a("h" + i + ".example", "192.0.2." + (10 + i));
        }
        // two such mechanisms are two lookups, not fourteen
        assertEquals(SpfResult.FAIL, record("v=spf1 mx:six.example mx:six.example -all"));
    }
}
