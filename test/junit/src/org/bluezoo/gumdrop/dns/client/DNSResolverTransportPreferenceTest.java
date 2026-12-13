/*
 * DNSResolverTransportPreferenceTest.java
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

import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Unit tests for issue #408: {@link DnsServerCapabilityCache}'s two
 * tiers (permanent seed table, temporary negative cache), and {@link
 * DnsResolver}'s automatic per-server transport preference and
 * fallback that uses it.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DNSResolverTransportPreferenceTest {

    @Before
    public void setUp() {
        DnsServerCapabilityCache.clear();
    }

    @After
    public void tearDown() {
        DnsServerCapabilityCache.clear();
    }

    // -- DnsServerCapabilityCache --

    @Test
    public void testUnknownServerHasNoKnownCapabilities() throws Exception {
        InetSocketAddress server = server("203.0.113.1");
        DnsServerCapabilities caps = DnsServerCapabilityCache.get(server);
        assertFalse(caps.isDoqSupported());
        assertFalse(caps.isDotSupported());
        assertFalse(caps.isDohSupported());
    }

    @Test
    public void testWellKnownResolversAreSeeded() throws Exception {
        for (String address : new String[] {"9.9.9.9", "149.112.112.112", "94.140.14.140",
                "94.140.14.141", "94.140.14.14", "94.140.15.15"}) {
            DnsServerCapabilities caps = DnsServerCapabilityCache.get(server(address));
            assertTrue(address + " should support DoQ", caps.isDoqSupported());
            assertTrue(address + " should support DoT", caps.isDotSupported());
            assertTrue(address + " should support DoH", caps.isDohSupported());
            assertEquals("/dns-query", caps.getDohPath());
        }
    }

    @Test
    public void testWellKnownIpv6ResolversAreSeeded() throws Exception {
        for (String address : new String[] {"2620:fe::fe", "2a10:50c0::1:ff"}) {
            assertTrue(address,
                    DnsServerCapabilityCache.get(server(address)).isDoqSupported());
        }
        assertTrue(DnsServerCapabilityCache.get(server("2606:4700:4700::1111")).isDotSupported());
    }

    /** Neither answers DNS over QUIC on port 853. */
    @Test
    public void testCloudflareAndGoogleAreNotSeededWithDoq() throws Exception {
        for (String address : new String[] {"8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1"}) {
            DnsServerCapabilities caps = DnsServerCapabilityCache.get(server(address));
            assertFalse(address, caps.isDoqSupported());
            assertTrue(address, caps.isDotSupported());
            assertTrue(address, caps.isDohSupported());
        }
    }

    @Test
    public void testMarkUnsupportedRoundTrips() throws Exception {
        InetSocketAddress server = server("9.9.9.9");
        assertFalse(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOQ));
        DnsServerCapabilityCache.markUnsupported(server, DnsTransportType.DOQ);
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOQ));
        // Marking one transport unsupported doesn't affect another for the same server.
        assertFalse(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOT));
    }

    @Test
    public void testClearResetsNegativeCacheNotWellKnownTable() throws Exception {
        InetSocketAddress server = server("9.9.9.9");
        DnsServerCapabilityCache.markUnsupported(server, DnsTransportType.DOQ);
        DnsServerCapabilityCache.clear();
        assertFalse(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOQ));
        // Seeded knowledge is permanent, unlike runtime-discovered state.
        assertTrue(DnsServerCapabilityCache.get(server).isDoqSupported());
    }

    // -- DnsResolver transport preference/fallback --

    @Test
    public void testPrefersDoqForWellKnownServer() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.addServer("9.9.9.9");
        resolver.open();

        assertEquals(Collections.singletonList(DnsTransportType.DOQ), resolver.attempted);
        resolver.close();
    }

    @Test
    public void testFallsThroughOnSynchronousOpenFailure() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, new FailingTransport());
        resolver.addServer("9.9.9.9");
        resolver.open();

        assertEquals(Arrays.asList(DnsTransportType.DOQ, DnsTransportType.DOT), resolver.attempted);
        assertTrue("DOQ should be recorded as unsupported after its open() failure",
                DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"), DnsTransportType.DOQ));
        resolver.close();
    }

    @Test
    public void testFallsThroughAllTheWayToPlainWhenEverythingElseFails() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, new FailingTransport());
        resolver.transports.put(DnsTransportType.DOT, new FailingTransport());
        resolver.transports.put(DnsTransportType.DOH, new FailingTransport());
        resolver.protocols("doq,dot,doh,udp");
        resolver.addServer("9.9.9.9");
        resolver.open();

        assertEquals(Arrays.asList(DnsTransportType.DOQ, DnsTransportType.DOT,
                DnsTransportType.DOH, DnsTransportType.PLAIN), resolver.attempted);
        InetSocketAddress server = server("9.9.9.9");
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOQ));
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOT));
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server, DnsTransportType.DOH));
        resolver.close();
    }

    @Test
    public void testUnknownServerGoesStraightToPlain() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.addServer("203.0.113.1"); // not a seeded well-known resolver
        resolver.open();

        assertEquals(Collections.singletonList(DnsTransportType.PLAIN), resolver.attempted);
        resolver.close();
    }

    @Test
    public void testKnownUnsupportedTransportIsSkippedOnNextOpen() throws Exception {
        InetSocketAddress server = server("9.9.9.9");
        DnsServerCapabilityCache.markUnsupported(server, DnsTransportType.DOQ);

        TestableResolver resolver = new TestableResolver();
        resolver.addServer("9.9.9.9");
        resolver.open();

        assertEquals(Collections.singletonList(DnsTransportType.DOT), resolver.attempted);
        resolver.close();
    }

    @Test
    public void testAsyncTransportErrorMarksUnsupportedForFutureOpens() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        resolver.addServer("9.9.9.9");
        resolver.open();

        assertNotNull("transport.open() should have captured the resolver's handler", doq.handler);
        doq.handler.onError(new IOException("simulated QUIC handshake failure"));

        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"), DnsTransportType.DOQ));
        resolver.close();
    }

    /**
     * Exercises the real (non-overridden) DOH branch of {@link
     * DnsResolver#newTransportInstance}, which loads the {@link
     * DoHTransportFactory} SPI -- unlike the other tests here, which
     * override that method entirely and so never touch the SPI lookup.
     * gumdrop-http.jar (with its {@code META-INF/services} registration)
     * is on this test's classpath, so the factory should resolve; a
     * core-only deployment without the HTTP module would instead see
     * this return null, which callers already handle by skipping to the
     * next preference.
     */
    @Test
    public void testDohTransportInstanceResolvesViaServiceLoader() {
        DnsResolver resolver = new DnsResolver();
        DnsServerCapabilities caps = DnsServerCapabilities.of(false, 0, false, 0, "/dns-query", 0);
        DnsClientTransport transport = resolver.newTransportInstance(DnsTransportType.DOH, caps);
        // Discovery is deterministic: the unit test resources carry a
        // META-INF/services descriptor naming DoHTransportFactoryImpl, so
        // it does not depend on whether the classpath holds a built
        // gumdrop-http.jar or plain class directories.
        assertNotNull("DoHTransportFactory should be discovered from the test "
                + "classpath's META-INF/services descriptor", transport);
    }

    @Test
    public void testExplicitTransportOverrideSkipsPreferenceSelection() throws Exception {
        RecordingTransport explicit = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transport(explicit);
        resolver.addServer("9.9.9.9");
        resolver.open();

        // newTransportInstance (the preference-selection seam) is never
        // consulted when an explicit transport is configured.
        assertTrue(resolver.attempted.isEmpty());
        assertNotNull(explicit.handler);
        resolver.close();
    }

    /**
     * Regression: an encrypted transport must not be opened on the
     * plaintext port (53) just because that's the port the server was
     * configured with -- DoQ/DoT/DoH almost never share it (RFC 7858
     * section 3.1 / RFC 9250 section 4.1.1: 853; RFC 8484 section 5.1: 443). Port 0 tells
     * the transport to use its own well-known default.
     */
    @Test
    public void testEncryptedTransportOpensWithDefaultPortNotPlaintextPort() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        resolver.addServer("9.9.9.9", 53);
        resolver.open();

        assertEquals(Collections.singletonList(DnsTransportType.DOQ), resolver.attempted);
        assertEquals("DoQ should open with port 0 (use transport default), not the plaintext port 53",
                0, doq.openedPort);
        resolver.close();
    }

    @Test
    public void testPlainTransportUsesTheConfiguredPort() throws Exception {
        TestableResolver resolver = new TestableResolver();
        RecordingTransport plain = new RecordingTransport();
        resolver.transports.put(DnsTransportType.PLAIN, plain);
        resolver.addServer("203.0.113.1", 5353); // not a seeded resolver, and a non-default port
        resolver.open();

        assertEquals(Collections.singletonList(DnsTransportType.PLAIN), resolver.attempted);
        assertEquals(5353, plain.openedPort);
        resolver.close();
    }

    // -- Helpers --

    private static InetSocketAddress server(String address) throws Exception {
        return new InetSocketAddress(InetAddress.getByName(address), 53);
    }

    // -- A transport that stays silent (RFC 8310 section 5.1: fall back) --

    @Test
    public void aSilentEncryptedTransportIsAbandonedForTheNext() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        RecordingTransport dot = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        resolver.transports.put(DnsTransportType.DOT, dot);
        resolver.addServer("9.9.9.9");
        resolver.open();
        resolver.query("silent.example.", DnsType.A, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
            }

            @Override
            public void onError(String error) {
                // closing the resolver fails what is still waiting
            }
        });
        assertEquals(1, doq.sent);
        assertEquals("not the whole query timeout", Long.valueOf(2000), doq.delays.get(0));
        doq.timers.get(0).run();
        assertEquals(1, dot.sent);
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"),
                DnsTransportType.DOQ));
        resolver.close();
    }

    // -- A transport that answered, then closed (an idle connection) --

    @Test
    public void aClosedTransportIsReopenedForTheNextQuery() throws Exception {
        RecordingTransport first = new RecordingTransport();
        RecordingTransport second = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, first);
        resolver.addServer("9.9.9.9");
        resolver.open();
        first.handler.onReceive(someResponse());

        // the server closes the idle connection
        first.closed = true;
        first.handler.onClosed();
        assertFalse("an idle close says nothing about the transport",
                DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"), DnsTransportType.DOQ));

        resolver.transports.put(DnsTransportType.DOQ, second);
        resolver.query("reopen.example.", DnsType.A, ignore());
        assertEquals(0, first.sent);
        assertEquals(1, second.sent);
        resolver.close();
    }

    @Test
    public void anErrorOnATransportThatHasAnsweredDoesNotRuleItOut() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        resolver.addServer("9.9.9.9");
        resolver.open();
        doq.handler.onReceive(someResponse());
        doq.handler.onError(new IOException("connection reset"));
        assertFalse(DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"),
                DnsTransportType.DOQ));
        resolver.close();
    }

    private static ByteBuffer someResponse() {
        return DnsMessage.createQuery(1, "earlier.example.", DnsType.A)
                .createResponse(new ArrayList<DnsResourceRecord>()).serialize();
    }

    private static DnsQueryCallback ignore() {
        return new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
            }

            @Override
            public void onError(String error) {
                // closing the resolver fails what is still waiting
            }
        };
    }

    // -- A transport that is merely silent: tried alongside, not waited for --

    private static final class Ladder {
        final RecordingTransport doq = new RecordingTransport();
        final RecordingTransport dot = new RecordingTransport();
        final RecordingTransport doh = new RecordingTransport();
        final RecordingTransport plain = new RecordingTransport();
        final TestableResolver resolver = new TestableResolver();

        Ladder() throws Exception {
            resolver.transports.put(DnsTransportType.DOQ, doq);
            resolver.transports.put(DnsTransportType.DOT, dot);
            resolver.transports.put(DnsTransportType.DOH, doh);
            resolver.transports.put(DnsTransportType.PLAIN, plain);
            resolver.protocols("doq,dot,doh,udp");
            resolver.addServer("9.9.9.9");
            resolver.open();
        }
    }

    private static void fire(RecordingTransport transport, long delay) {
        int i = transport.delays.lastIndexOf(Long.valueOf(delay));
        assertTrue("a timer of " + delay + "ms: " + transport.delays, i >= 0);
        transport.timers.get(i).run();
    }

    @Test
    public void aSilentTransportIsJoinedByTheNextAfterAHeadStart() throws Exception {
        Ladder l = new Ladder();
        l.resolver.query("slow.example.", DnsType.A, ignore());
        assertEquals(0, l.dot.sent);

        fire(l.doq, 250);
        assertEquals(1, l.dot.sent);
        assertFalse("the first is still in the running", l.doq.closed);

        l.dot.handler.onReceive(someResponse());
        l.resolver.query("next.example.", DnsType.A, ignore());
        assertEquals("the one that answered is used", 2, l.dot.sent);
        l.resolver.close();
    }

    /** Slowness alone must not put a query on the wire in clear. */
    @Test
    public void plaintextIsTriedOnlyAfterALongerWait() throws Exception {
        Ladder l = new Ladder();
        l.resolver.query("blocked.example.", DnsType.A, ignore());
        fire(l.doq, 250);
        fire(l.doq, 250);
        assertEquals(1, l.doh.sent);
        assertEquals(0, l.plain.sent);
        fire(l.doq, 1000);
        assertEquals(1, l.plain.sent);
        l.resolver.close();
    }

    @Test
    public void aPreferredTransportThatConnectsLateIsTakenBack() throws Exception {
        Ladder l = new Ladder();
        l.resolver.query("late.example.", DnsType.A, ignore());
        fire(l.doq, 250);
        l.dot.handler.onReceive(someResponse());
        l.doq.handler.onConnected();

        int before = l.doq.sent;
        l.resolver.query("after.example.", DnsType.A, ignore());
        assertEquals(before + 1, l.doq.sent);
        assertTrue(l.dot.closed);
        l.resolver.close();
    }

    @Test
    public void aConnectedTransportIsGivenItsTimeToAnswer() throws Exception {
        Ladder l = new Ladder();
        l.resolver.query("thinking.example.", DnsType.A, ignore());
        l.doq.handler.onConnected();
        fire(l.doq, 250);
        assertEquals("nothing is blocked: no second attempt", 0, l.dot.sent);
        l.resolver.close();
    }

    @Test
    public void aTransportStillSilentAfterTheProbeWindowIsRemembered() throws Exception {
        Ladder l = new Ladder();
        l.resolver.query("dropped.example.", DnsType.A, ignore());
        fire(l.doq, 250);
        l.dot.handler.onReceive(someResponse());
        fire(l.dot, 2000);
        assertTrue(l.doq.closed);
        assertTrue(DnsServerCapabilityCache.isKnownUnsupported(server("9.9.9.9"),
                DnsTransportType.DOQ));
        l.resolver.close();
    }

    // -- Settings --

    @Test
    public void theTransportTimingsCanBeChanged() throws Exception {
        Ladder l = new Ladder();
        l.resolver.transportHeadStartMs(40).plaintextHeadStartMs(90).encryptedProbeMs(700);
        l.resolver.query("tuned.example.", DnsType.A, ignore());
        assertTrue(l.doq.delays.toString(), l.doq.delays.contains(Long.valueOf(700)));
        fire(l.doq, 40);
        fire(l.doq, 40);
        fire(l.doq, 90);
        assertEquals(1, l.plain.sent);
        l.resolver.close();
    }

    @Test
    public void aHeadStartOfZeroWaitsForTheProbeInstead() throws Exception {
        Ladder l = new Ladder();
        l.resolver.transportHeadStartMs(0);
        l.resolver.query("patient.example.", DnsType.A, ignore());
        assertEquals("only the probe timer", Collections.singletonList(Long.valueOf(2000)),
                l.doq.delays);
        l.resolver.close();
    }

    @Test
    public void dohIsNotUsedUnlessAskedFor() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, new FailingTransport());
        resolver.transports.put(DnsTransportType.DOT, new FailingTransport());
        resolver.addServer("9.9.9.9");
        resolver.open();
        assertEquals(Arrays.asList(DnsTransportType.DOQ, DnsTransportType.DOT,
                DnsTransportType.PLAIN), resolver.attempted);
        resolver.close();
    }

    @Test
    public void theListGivesTheOrderOfPreference() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.protocols("DoT, doq");
        resolver.addServer("9.9.9.9");
        resolver.open();
        assertEquals(Collections.singletonList(DnsTransportType.DOT), resolver.attempted);
        resolver.close();
    }

    /** Never in clear when udp is not listed, whatever goes wrong. */
    @Test
    public void withoutUdpNothingIsSentInClear() throws Exception {
        Ladder l = new Ladder();
        l.resolver.close();
        l.resolver.protocols("doq,doh");
        l.resolver.open();
        l.resolver.query("private.example.", DnsType.A, ignore());
        l.doq.handler.onError(new IOException("refused"));
        l.doh.handler.onError(new IOException("refused"));
        fire(l.doh, 2000);
        assertEquals(0, l.plain.sent);
        assertEquals(0, l.dot.sent);
        assertTrue(!l.resolver.attempted.contains(DnsTransportType.PLAIN));
        l.resolver.close();
    }

    @Test
    public void withoutUdpARememberedFailureIsTriedAgain() throws Exception {
        InetSocketAddress server = server("9.9.9.9");
        DnsServerCapabilityCache.markUnsupported(server, DnsTransportType.DOQ);
        DnsServerCapabilityCache.markUnsupported(server, DnsTransportType.DOT);
        TestableResolver resolver = new TestableResolver();
        resolver.protocols("doq,dot");
        resolver.addServer("9.9.9.9");
        resolver.open();
        assertEquals(Collections.singletonList(DnsTransportType.DOQ), resolver.attempted);
        resolver.close();
    }

    /** Listing only encrypted protocols says the server has them. */
    @Test
    public void anUnknownServerIsTriedWithWhatIsListed() throws Exception {
        TestableResolver resolver = new TestableResolver();
        resolver.protocols("dot");
        resolver.addServer("203.0.113.9");
        resolver.open();
        assertEquals(Collections.singletonList(DnsTransportType.DOT), resolver.attempted);
        resolver.close();
    }

    @Test(expected = IllegalArgumentException.class)
    public void anUnknownProtocolIsRejected() {
        new DnsResolver().protocols("doq,carrier-pigeon");
    }

    // -- A transport that reports failure --

    /** There is nothing to wait for once a transport has said it failed. */
    @Test
    public void aRefusedTransportIsAbandonedAtOnce() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        RecordingTransport dot = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        resolver.transports.put(DnsTransportType.DOT, dot);
        resolver.addServer("9.9.9.9");
        resolver.open();
        resolver.query("refused.example.", DnsType.A, ignore());

        doq.handler.onError(new IOException("handshake refused"));
        assertEquals("sent again over the next transport, no timer fired", 1, dot.sent);
        resolver.close();
    }

    /** IPv6 is preferred: a refusal there says nothing is wrong with the path. */
    @Test
    public void aRefusedTransportOnAnIpv6FallbackStaysOnIpv6() throws Exception {
        PerServerResolver resolver = new PerServerResolver();
        resolver.addWellKnownPublicFallbacks();
        resolver.open();
        resolver.query("refused6.example.", DnsType.A, ignore());
        RecordingTransport first = resolver.opened.get(0);
        int opened = resolver.opened.size();

        first.handler.onError(new IOException("handshake refused"));
        assertEquals("one transport opened in its place", opened + 1, resolver.opened.size());
        RecordingTransport next = resolver.opened.get(opened);
        assertEquals(first.address, next.address);
        assertEquals(1, next.sent);
        resolver.close();
    }

    private static final class PerServerResolver extends DnsResolver {
        final List<RecordingTransport> opened = new ArrayList<RecordingTransport>();

        @Override
        DnsClientTransport newTransportInstance(DnsTransportType type, DnsServerCapabilities caps) {
            RecordingTransport transport = new RecordingTransport();
            opened.add(transport);
            return transport;
        }

        @Override
        boolean hostHasGlobalIpv6() {
            return true;
        }
    }

    // -- Queries from other threads --

    /** Transports and their connections belong to the resolver's loop. */
    @Test
    public void aQueryFromAnotherThreadIsSentOnTheLoop() throws Exception {
        RecordingTransport doq = new RecordingTransport();
        TestableResolver resolver = new TestableResolver();
        resolver.transports.put(DnsTransportType.DOQ, doq);
        ElsewhereLoop loop = new ElsewhereLoop();
        resolver.selectorLoop(loop);
        resolver.addServer("9.9.9.9");
        resolver.open();

        resolver.query("elsewhere.example.", DnsType.A, ignore());
        assertEquals("nothing is sent by the calling thread", 0, doq.sent);
        loop.runTasks();
        assertEquals(1, doq.sent);
        resolver.close();
    }

    /** A running loop on some other thread, which runs tasks when told to. */
    private static final class ElsewhereLoop extends SelectorLoop {
        private Thread owner = new Thread("elsewhere");
        private final List<Runnable> tasks = new ArrayList<Runnable>();

        ElsewhereLoop() {
            super(0);
        }

        @Override
        public Thread getThread() {
            return owner;
        }

        @Override
        public boolean tryInvokeLater(Runnable task) {
            tasks.add(task);
            return true;
        }

        void runTasks() {
            List<Runnable> copy = new ArrayList<Runnable>(tasks);
            tasks.clear();
            Thread other = owner;
            owner = Thread.currentThread();
            for (int i = 0; i < copy.size(); i++) {
                copy.get(i).run();
            }
            owner = other;
        }
    }

    // -- Test doubles --

    private static class RecordingTransport implements DnsClientTransport {
        DnsClientTransportHandler handler;
        int openedPort = Integer.MIN_VALUE;
        InetAddress address;
        int sent;
        boolean closed;
        final List<Long> delays = new ArrayList<Long>();
        final List<Runnable> timers = new ArrayList<Runnable>();

        @Override
        public void open(InetAddress server, int port, SelectorLoop loop,
                         DnsClientTransportHandler handler) {
            this.address = server;
            this.handler = handler;
            this.openedPort = port;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void send(ByteBuffer data) {
            sent++;
        }

        @Override
        public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
            delays.add(Long.valueOf(delayMs));
            timers.add(callback);
            return new TimerHandle() {
                @Override public void cancel() { }
                @Override public boolean isCancelled() { return false; }
            };
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static class FailingTransport implements DnsClientTransport {
        @Override
        public void open(InetAddress server, int port, SelectorLoop loop,
                         DnsClientTransportHandler handler) throws IOException {
            throw new IOException("simulated open failure");
        }

        @Override
        public void send(ByteBuffer data) {
        }

        @Override
        public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
            return null;
        }

        @Override
        public void close() {
        }
    }

    /**
     * Resolver subclass overriding {@link DnsResolver#newTransportInstance}
     * to return pre-configured mocks per type instead of real network
     * transports, and recording which types were attempted, in order.
     */
    private static class TestableResolver extends DnsResolver {
        final Map<DnsTransportType, DnsClientTransport> transports =
                new EnumMap<>(DnsTransportType.class);
        final List<DnsTransportType> attempted = new ArrayList<>();

        @Override
        DnsClientTransport newTransportInstance(DnsTransportType type, DnsServerCapabilities caps) {
            attempted.add(type);
            DnsClientTransport transport = transports.get(type);
            return transport != null ? transport : new RecordingTransport();
        }
    }
}
