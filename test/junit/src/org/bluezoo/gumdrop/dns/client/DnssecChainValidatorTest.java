/*
 * DnssecChainValidatorTest.java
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

package org.bluezoo.gumdrop.dns.client;

import org.bluezoo.gumdrop.dns.DnsClass;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.dns.DnssecStatus;
import org.junit.Before;
import org.junit.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.bluezoo.gumdrop.dns.client.DnssecTestFixtures.*;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.*;

/**
 * Tests for {@link DnssecChainValidator} using signed data and a canned resolver.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DnssecChainValidatorTest {

    private CannedResolver resolver;
    private DnssecTrustAnchor anchors;
    private DnssecChainValidator validator;
    private DnssecStatus status;
    private DnsMessage seen;
    private int calls;

    private final DnssecValidationCallback callback = new DnssecValidationCallback() {
        @Override
        public void onValidated(DnssecStatus s, DnsMessage response) {
            status = s;
            seen = response;
            calls++;
        }
    };

    @Before
    public void setUp() {
        resolver = new CannedResolver();
        anchors = new DnssecTrustAnchor();
        anchors.clear();
        validator = new DnssecChainValidator(resolver, anchors);
    }

    private static List<DnsResourceRecord> a(String name) throws Exception {
        return list(DnsResourceRecord.a(name, 300, InetAddress.getByName("192.0.2.1")));
    }

    private static List<DnsResourceRecord> concat(List<DnsResourceRecord> x,
                                                  DnsResourceRecord... more) {
        List<DnsResourceRecord> out = new ArrayList<DnsResourceRecord>(x);
        for (int i = 0; i < more.length; i++) {
            out.add(more[i]);
        }
        return out;
    }

    private DnsMessage run(List<DnsResourceRecord> answers,
                           List<DnsResourceRecord> authorities) {
        DnsMessage m = message(answers, authorities);
        validator.validate(m, callback);
        return m;
    }

    private static List<DnsResourceRecord> none() {
        return Collections.<DnsResourceRecord>emptyList();
    }

    @Test
    public void testEmptyResponseIsInsecure() {
        DnsMessage m = run(none(), none());
        assertEquals(DnssecStatus.INSECURE, status);
        assertSame(m, seen);
    }

    @Test
    public void testUnknownTypeIsInsecure() {
        DnsResourceRecord unknown = new DnsResourceRecord("x.example.com.", null, 65280,
                null, 1, 30, new byte[] {1});
        run(list(unknown), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testNoRrsigIsInsecure() throws Exception {
        run(a("www.example.com."), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testExpiredSignatureIsBogus() throws Exception {
        TestKey zsk = ecdsaP256("example.com.", 256);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        long n = now();
        DnsResourceRecord sig = sign(rrset, zsk, "example.com.", n - 7200, n - 3600);
        run(concat(rrset, sig), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void testSecureWithKeysInAnswerAndDirectAnchor() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        anchors.addDNSKEYAnchor("example.com.", ksk.dnskey);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.SECURE, status);
        assertEquals(1, calls);
        assertTrue(resolver.asked.isEmpty());
    }

    @Test
    public void testNoMatchingKeyIsBogus() throws Exception {
        TestKey signer = ecdsaP256("example.com.", 257);
        TestKey other = ed25519("example.com.", 257);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, signer, "example.com.");
        run(concat(rrset, sig, other.dnskey), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void testBadSignatureIsBogus() throws Exception {
        TestKey zsk = ecdsaP256("example.com.", 257);
        List<DnsResourceRecord> signed = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(signed, zsk, "example.com.");
        List<DnsResourceRecord> forged = list(DnsResourceRecord.a("www.example.com.", 300,
                InetAddress.getByName("203.0.113.5")));
        run(concat(forged, sig, zsk.dnskey), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void testFetchesDnskeyWhenAbsent() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        anchors.addDNSKEYAnchor("example.com.", ksk.dnskey);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        resolver.put("example.com.", DnsType.DNSKEY,
                message(list(ksk.dnskey), none()));
        run(concat(rrset, sig), none());
        assertEquals(DnssecStatus.SECURE, status);
        assertEquals("example.com/DNSKEY", resolver.asked.get(0));
    }

    @Test
    public void testDnskeyFetchErrorIsIndeterminate() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        resolver.putError("example.com.", DnsType.DNSKEY, "timeout");
        run(concat(rrset, sig), none());
        assertEquals(DnssecStatus.INDETERMINATE, status);
    }

    @Test
    public void testEmptyDnskeyResponseIsInsecure() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        resolver.put("example.com.", DnsType.DNSKEY, message(none(), none()));
        run(concat(rrset, sig), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    /** Builds zone example.com signed by KSK, with DS in parent "com." signed by a trusted key. */
    private List<DnsResourceRecord> setUpTwoLevelChain(TestKey ksk, TestKey parentKey)
            throws Exception {
        DnsResourceRecord ds = ds(ksk, 2);
        DnsResourceRecord dsSig = signCurrent(list(ds), parentKey, "com.");
        resolver.put("example.com.", DnsType.DS, message(list(ds, dsSig), none()));
        resolver.put("com.", DnsType.DNSKEY, message(list(parentKey.dnskey), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        return concat(rrset, sig, ksk.dnskey);
    }

    @Test
    public void testSecureViaDsChain() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        anchors.addDNSKEYAnchor("com.", parent.dnskey);
        List<DnsResourceRecord> answers = setUpTwoLevelChain(ksk, parent);
        run(answers, none());
        assertEquals(DnssecStatus.SECURE, status);
    }

    private DnssecStatus runAt(long epochSeconds) throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        anchors.addDNSKEYAnchor("com.", parent.dnskey);
        List<DnsResourceRecord> answers = setUpTwoLevelChain(ksk, parent);
        validator.clock(java.time.Clock.fixed(
                java.time.Instant.ofEpochSecond(epochSeconds), java.time.ZoneOffset.UTC));
        run(answers, none());
        return status;
    }

    @Test
    public void testFixedClockInsideValidityWindowIsSecure() throws Exception {
        assertEquals(DnssecStatus.SECURE, runAt(now()));
    }

    @Test
    public void testFixedClockAfterExpiryIsBogus() throws Exception {
        assertEquals(DnssecStatus.BOGUS, runAt(now() + 7200));
    }

    @Test
    public void testFixedClockBeforeInceptionIsBogus() throws Exception {
        assertEquals(DnssecStatus.BOGUS, runAt(now() - 7200));
    }

    @Test
    public void testDsMismatchIsBogus() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        TestKey wrong = ecdsaP256("example.com.", 257);
        DnsResourceRecord ds = ds(wrong, 2);
        DnsResourceRecord dsSig = signCurrent(list(ds), parent, "com.");
        resolver.put("example.com.", DnsType.DS, message(list(ds, dsSig), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    /**
     * A DS RRset whose only digest type is SHA-1 gives this validator no
     * supported path from the parent (RFC 4035 section 5.2), so once the DS
     * RRset itself is authenticated the zone is insecure rather than bogus.
     */
    @Test
    public void testSha1OnlyDsIsInsecure() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        anchors.addDNSKEYAnchor("com.", parent.dnskey);
        DnsResourceRecord ds = ds(ksk, 1);
        DnsResourceRecord dsSig = signCurrent(list(ds), parent, "com.");
        resolver.put("example.com.", DnsType.DS, message(list(ds, dsSig), none()));
        resolver.put("com.", DnsType.DNSKEY, message(list(parent.dnskey), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    /**
     * The downgrade guard: a forged DS RRset (signed by a key the parent does
     * not hold) that offers only SHA-1 must not turn a signed zone insecure.
     */
    @Test
    public void testForgedSha1OnlyDsIsNotInsecure() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        TestKey attacker = ecdsaP256("com.", 257);
        anchors.addDNSKEYAnchor("com.", parent.dnskey);
        DnsResourceRecord ds = ds(ksk, 1);
        DnsResourceRecord dsSig = signCurrent(list(ds), attacker, "com.");
        resolver.put("example.com.", DnsType.DS, message(list(ds, dsSig), none()));
        resolver.put("com.", DnsType.DNSKEY, message(list(parent.dnskey), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertNotEquals(DnssecStatus.INSECURE, status);
        assertNotEquals(DnssecStatus.SECURE, status);
    }

    /** A matching SHA-1 DS must not rescue a SHA-256 DS that does not match. */
    @Test
    public void testSha1MatchDoesNotRescueMismatchedSha256Ds() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        TestKey wrong = ecdsaP256("example.com.", 257);
        anchors.addDNSKEYAnchor("com.", parent.dnskey);
        DnsResourceRecord dsSha1 = ds(ksk, 1);
        DnsResourceRecord dsSha256 = ds(wrong, 2);
        DnsResourceRecord dsSig = signCurrent(list(dsSha1, dsSha256), parent, "com.");
        resolver.put("example.com.", DnsType.DS,
                message(list(dsSha1, dsSha256, dsSig), none()));
        resolver.put("com.", DnsType.DNSKEY, message(list(parent.dnskey), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void testNoDsIsInsecure() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        resolver.put("example.com.", DnsType.DS, message(none(), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testDsFetchErrorIsIndeterminate() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        resolver.putError("example.com.", DnsType.DS, "refused");
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.INDETERMINATE, status);
    }

    @Test
    public void testDsWithoutRrsigIsInsecureWhenKeyUntrusted() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        DnsResourceRecord ds = ds(ksk, 2);
        resolver.put("example.com.", DnsType.DS, message(list(ds), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testParentDnskeyFetchErrorIsIndeterminate() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        List<DnsResourceRecord> answers = setUpTwoLevelChain(ksk, parent);
        resolver.putError("com.", DnsType.DNSKEY, "timeout");
        run(answers, none());
        assertEquals(DnssecStatus.INDETERMINATE, status);
    }

    @Test
    public void testParentWithNoKeysIsInsecure() throws Exception {
        TestKey ksk = ecdsaP256("example.com.", 257);
        TestKey parent = ecdsaP256("com.", 257);
        List<DnsResourceRecord> answers = setUpTwoLevelChain(ksk, parent);
        resolver.put("com.", DnsType.DNSKEY, message(none(), none()));
        run(answers, none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testSelfSignedDsIsBogus() throws Exception {
        // RFC 4035 section 2.4: only the parent may sign a zone's DS
        TestKey ksk = ecdsaP256("example.com.", 257);
        DnsResourceRecord ds = ds(ksk, 2);
        DnsResourceRecord dsSig = signCurrent(list(ds), ksk, "example.com.");
        resolver.put("example.com.", DnsType.DS, message(list(ds, dsSig), none()));
        resolver.put("example.com.", DnsType.DNSKEY, message(list(ksk.dnskey), none()));
        List<DnsResourceRecord> rrset = a("www.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, ksk, "example.com.");
        run(concat(rrset, sig, ksk.dnskey), none());
        assertEquals(DnssecStatus.BOGUS, status);
        assertEquals(1, calls);
    }

    @Test
    public void testNegativeResponseWithoutNsecIsInsecure() {
        run(none(), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testNsecWithoutRrsigIsInsecure() {
        DnsResourceRecord nsec = nsec("a.example.com.", "c.example.com.", new int[] {1});
        run(none(), list(nsec));
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testNsec3WithoutRrsigIsInsecure() {
        DnsResourceRecord n3 = nsec3("AAAA.example.com.", 1, 0, new byte[0],
                new byte[20], new int[] {1});
        run(none(), list(n3));
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void testNsecExpiredIsBogus() throws Exception {
        TestKey zsk = ecdsaP256("example.com.", 257);
        DnsResourceRecord nsec = nsec("a.example.com.", "c.example.com.", new int[] {1});
        long n = now();
        DnsResourceRecord sig = sign(list(nsec), zsk, "example.com.", n - 7200, n - 3600);
        run(none(), list(nsec, sig));
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void testNsecSecure() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord nsec = nsec("a.example.com.", "c.example.com.", new int[] {1});
        DnsResourceRecord sig = signCurrent(list(nsec), zsk, "example.com.");
        ask("a.example.com.", DnsType.AAAA, 0, none(), list(nsec, sig));
        assertEquals(DnssecStatus.SECURE, status);
    }

    @Test
    public void testNsec3Secure() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord n3 = matching("a.example.com.", "example.com.", new int[] {1});
        DnsResourceRecord sig = signCurrent(list(n3), zsk, "example.com.");
        ask("a.example.com.", DnsType.AAAA, 0, none(), list(n3, sig));
        assertEquals(DnssecStatus.SECURE, status);
    }

    // -- What a signature is allowed to speak for --

    /** A trusted zone whose keys the canned resolver serves. */
    private TestKey zone(String name) throws Exception {
        TestKey key = ecdsaP256(name, 257);
        anchors.addDNSKEYAnchor(name, key.dnskey);
        resolver.put(name, DnsType.DNSKEY, message(list(key.dnskey), none()));
        return key;
    }

    private void ask(String name, DnsType type, int rcode,
                     List<DnsResourceRecord> answers,
                     List<DnsResourceRecord> authorities) {
        validator.validate(DnssecTestFixtures.reply(name, type, rcode, answers,
                authorities), callback);
    }

    private static DnsResourceRecord matching(String name, String zone, int[] types) {
        byte[] hash = DnssecValidator.nsec3Hash(name, 1, 0, new byte[0]);
        byte[] next = hash.clone();
        next[next.length - 1]++;
        return nsec3(DnssecValidator.base32HexEncode(hash) + "." + zone, 1, 0,
                new byte[0], next, types);
    }

    @Test
    public void aZoneCannotSignForNamesOutsideIt() throws Exception {
        TestKey evil = zone("evil.example.");
        List<DnsResourceRecord> rrset = a("www.bank.example.");
        DnsResourceRecord sig = signCurrent(rrset, evil, "evil.example.");
        ask("www.bank.example.", DnsType.A, 0, concat(rrset, sig), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void everyRecordSetInAnAnswerIsChecked() throws Exception {
        TestKey zsk = zone("example.com.");
        List<DnsResourceRecord> cname = list(DnsResourceRecord.cname(
                "www.example.com.", 300, "host.example.net."));
        DnsResourceRecord sig = signCurrent(cname, zsk, "example.com.");
        List<DnsResourceRecord> all = concat(cname, sig);
        all.addAll(a("host.example.net."));
        ask("www.example.com.", DnsType.A, 0, all, none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void aForgedSecondRecordSetIsBogus() throws Exception {
        TestKey zsk = zone("example.com.");
        List<DnsResourceRecord> cname = list(DnsResourceRecord.cname(
                "www.example.com.", 300, "host.example.com."));
        List<DnsResourceRecord> address = a("host.example.com.");
        DnsResourceRecord sig = signCurrent(cname, zsk, "example.com.");
        DnsResourceRecord other = signCurrent(address, zsk, "example.com.");
        List<DnsResourceRecord> all = concat(cname, sig, other);
        all.add(DnsResourceRecord.a("host.example.com.", 300,
                InetAddress.getByName("203.0.113.5")));
        ask("www.example.com.", DnsType.A, 0, all, none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void signedRecordsForAnotherNameDoNotAnswer() throws Exception {
        TestKey zsk = zone("example.com.");
        List<DnsResourceRecord> rrset = a("other.example.com.");
        DnsResourceRecord sig = signCurrent(rrset, zsk, "example.com.");
        ask("www.example.com.", DnsType.A, 0, concat(rrset, sig), none());
        assertNotEquals(DnssecStatus.SECURE, status);
    }

    @Test
    public void aDenialOfAnotherNameProvesNothing() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord nsec = nsec("a.example.com.", "b.example.com.", new int[] {1});
        DnsResourceRecord sig = signCurrent(list(nsec), zsk, "example.com.");
        ask("www.example.com.", DnsType.A, DnsMessage.RCODE_NXDOMAIN, none(),
                list(nsec, sig));
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void aDenialOfATypeThatExistsProvesNothing() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord n3 = matching("a.example.com.", "example.com.", new int[] {1});
        DnsResourceRecord sig = signCurrent(list(n3), zsk, "example.com.");
        ask("a.example.com.", DnsType.A, 0, none(), list(n3, sig));
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void aNameAndItsWildcardDeniedIsSecure() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord apex = nsec("example.com.", "a.example.com.", new int[] {2, 6});
        DnsResourceRecord gap = nsec("a.example.com.", "c.example.com.", new int[] {1});
        ask("b.example.com.", DnsType.A, DnsMessage.RCODE_NXDOMAIN, none(),
                list(apex, signCurrent(list(apex), zsk, "example.com."),
                        gap, signCurrent(list(gap), zsk, "example.com.")));
        assertEquals(DnssecStatus.SECURE, status);
    }

    @Test
    public void anUnsignedProofBesideASignedOneIsBogus() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord nsec = nsec("a.example.com.", "c.example.com.", new int[] {1});
        DnsResourceRecord extra = nsec("x.a.example.com.", "z.a.example.com.", new int[] {1});
        ask("a.example.com.", DnsType.AAAA, 0, none(),
                list(nsec, signCurrent(list(nsec), zsk, "example.com."), extra));
        assertEquals(DnssecStatus.BOGUS, status);
    }

    // -- Unsigned data has to be shown to be allowed to be unsigned --

    /** The DS answer from example.com for a child: none, and this is why. */
    private void noDs(TestKey zsk, String child, int[] types) throws Exception {
        DnsResourceRecord n3 = matching(child, "example.com.", types);
        resolver.put(child, DnsType.DS, DnssecTestFixtures.reply(child, DnsType.DS, 0, none(),
                list(n3, signCurrent(list(n3), zsk, "example.com."))));
    }

    @Test
    public void strippedSignaturesInASignedZoneAreBogus() throws Exception {
        TestKey zsk = zone("example.com.");
        noDs(zsk, "www.example.com.", new int[] {1});
        ask("www.example.com.", DnsType.A, 0, a("www.example.com."), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void anUnsignedDelegationIsInsecure() throws Exception {
        TestKey zsk = zone("example.com.");
        noDs(zsk, "sub.example.com.", new int[] {2});
        ask("www.sub.example.com.", DnsType.A, 0, a("www.sub.example.com."), none());
        assertEquals(DnssecStatus.INSECURE, status);
    }

    @Test
    public void aDenialWithoutProofInASignedZoneIsBogus() throws Exception {
        TestKey zsk = zone("example.com.");
        noDs(zsk, "www.example.com.", new int[] {1});
        ask("www.example.com.", DnsType.AAAA, 0, none(), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void anUnprovenMissingDsDoesNotMakeADelegationInsecure() throws Exception {
        zone("example.com.");
        resolver.put("sub.example.com.", DnsType.DS, message(none(), none()));
        ask("sub.example.com.", DnsType.A, 0, a("sub.example.com."), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    // -- Wildcard expansion (RFC 4035 section 5.3.4) --

    private static DnsResourceRecord renamed(DnsResourceRecord rr, String name) {
        return new DnsResourceRecord(name, rr.getType(), DnsClass.IN, rr.getTTL(),
                rr.getRData());
    }

    /** An address for the name, as expanded from *.example.com and its signature. */
    private List<DnsResourceRecord> expanded(TestKey zsk, String name) throws Exception {
        List<DnsResourceRecord> wild = a("*.example.com.");
        DnsResourceRecord sig = signCurrent(wild, zsk, "example.com.");
        return list(renamed(wild.get(0), name), renamed(sig, name));
    }

    @Test
    public void aWildcardAnswerWithProofTheNameIsNotThereIsSecure() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord gap = nsec("a.example.com.", "z.example.com.", new int[] {1});
        ask("host.example.com.", DnsType.A, 0, expanded(zsk, "host.example.com."),
                list(gap, signCurrent(list(gap), zsk, "example.com.")));
        assertEquals(DnssecStatus.SECURE, status);
    }

    @Test
    public void aWildcardAnswerWithoutThatProofIsBogus() throws Exception {
        TestKey zsk = zone("example.com.");
        ask("host.example.com.", DnsType.A, 0, expanded(zsk, "host.example.com."), none());
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void aWildcardCannotReplaceANameThatExists() throws Exception {
        TestKey zsk = zone("example.com.");
        DnsResourceRecord there = nsec("host.example.com.", "z.example.com.", new int[] {1});
        ask("host.example.com.", DnsType.A, 0, expanded(zsk, "host.example.com."),
                list(there, signCurrent(list(there), zsk, "example.com.")));
        assertEquals(DnssecStatus.BOGUS, status);
    }

    @Test
    public void aWildcardAnswerNeedsTheNextCloserNameCovered() throws Exception {
        TestKey zsk = zone("example.com.");
        // a span holding the hash of host.example.com and nothing else
        byte[] hash = DnssecValidator.nsec3Hash("host.example.com.", 1, 0, new byte[0]);
        byte[] before = hash.clone();
        before[before.length - 1]--;
        byte[] after = hash.clone();
        after[after.length - 1]++;
        DnsResourceRecord gap = nsec3(DnssecValidator.base32HexEncode(before)
                + ".example.com.", 1, 0, new byte[0], after, new int[] {1});
        ask("a.host.example.com.", DnsType.A, 0, expanded(zsk, "a.host.example.com."),
                list(gap, signCurrent(list(gap), zsk, "example.com.")));
        assertEquals(DnssecStatus.SECURE, status);
    }

    @Test
    public void testParentZone() {
        assertEquals(".", DnssecChainValidator.parentZone(null));
        assertEquals(".", DnssecChainValidator.parentZone(""));
        assertEquals(".", DnssecChainValidator.parentZone("."));
        assertEquals(".", DnssecChainValidator.parentZone("com"));
        assertEquals(".", DnssecChainValidator.parentZone("com."));
        assertEquals("example.com.", DnssecChainValidator.parentZone("www.example.com."));
        assertEquals("com", DnssecChainValidator.parentZone("example.com"));
    }
}
