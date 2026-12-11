/*
 * TcpEndpointIdleTimeoutTest.java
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.testsupport.InlineSelectorLoop;
import org.bluezoo.gumdrop.testsupport.StubSocketChannel;
import org.junit.Test;

/**
 * The idle timeout every server connection gets from its listener, which a
 * protocol may replace: what counts as activity, what suspends it, and what
 * happens when it runs out.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TcpEndpointIdleTimeoutTest {

    private static final InetSocketAddress LOCAL = new InetSocketAddress("127.0.0.1", 21);
    private static final InetSocketAddress REMOTE = new InetSocketAddress("127.0.0.1", 40000);

    private static final class Quiet implements ProtocolHandler {
        @Override public void receive(ByteBuffer data) { data.position(data.limit()); }
        @Override public void connected(Endpoint ep) { }
        @Override public void securityEstablished(SecurityInfo info) { }
        @Override public void disconnected() { }
        @Override public void error(Exception cause) { }
    }

    /** Takes a byte at a time, leaving the rest: never finds the end of its token. */
    private static final class Partial implements ProtocolHandler {
        boolean consumeAll;
        @Override public void receive(ByteBuffer data) {
            if (consumeAll) {
                data.position(data.limit());
            }
        }
        @Override public void connected(Endpoint ep) { }
        @Override public void securityEstablished(SecurityInfo info) { }
        @Override public void disconnected() { }
        @Override public void error(Exception cause) { }
    }

    private static final class Plain extends TcpListener {
        @Override
        protected ProtocolHandler createHandler() {
            return null;
        }

        @Override
        public String getDescription() {
            return "plain";
        }
    }

    private static final class Watcher implements Endpoint.IdleHandler {
        boolean busy;
        boolean writes = true;
        int expired;

        @Override public boolean isBusy() { return busy; }
        @Override public boolean countsWrites() { return writes; }
        @Override public void idleExpired() { expired++; }
    }

    private static TcpEndpoint accepted(long idleMs) throws IOException {
        TcpEndpoint ep = new TcpEndpoint(new Quiet());
        ep.setChannel(new StubSocketChannel(LOCAL, REMOTE));
        ep.setSelectorLoop(new InlineSelectorLoop());
        ep.init();
        Plain listener = new Plain();
        listener.idleTimeoutMs(idleMs);
        listener.readTimeoutMs(0L);
        ep.setListener(listener, REMOTE);
        ep.connected();
        return ep;
    }

    private static void age(TcpEndpoint ep, long ms) {
        ep.advanceClockForTesting(ms);
        ep.checkIdle();
    }

    private static void read(TcpEndpoint ep) throws IOException {
        ByteBuffer in = ep.prepareNetInForRead();
        in.put((byte) 'x');
        in.flip();
        ep.processInbound();
    }

    @Test
    public void aSilentConnectionIsClosedWhenTheListenersTimeoutPasses() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        // the clock also runs for real between the calls, so leave room
        age(ep, 500L);
        assertFalse(ep.isClosing());
        age(ep, 600L);
        assertTrue(ep.isClosing());
    }

    @Test
    public void readingMovesTheTimeoutOn() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        age(ep, 800L);
        read(ep);
        age(ep, 800L);
        assertFalse("800 ms since the read", ep.isClosing());
        age(ep, 300L);
        assertTrue(ep.isClosing());
    }

    @Test
    public void writingMovesTheTimeoutOn() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        age(ep, 800L);
        ep.socketBytesWritten(10);
        age(ep, 800L);
        assertFalse(ep.isClosing());
    }

    @Test
    public void aHandlerCanLeaveWritesOut() throws IOException {
        TcpEndpoint ep = accepted(0L);
        Watcher w = new Watcher();
        w.writes = false;
        ep.setIdleTimeout(1000L, w);
        age(ep, 800L);
        ep.socketBytesWritten(10);
        age(ep, 800L);
        assertEquals("only what was written", 1, w.expired);
    }

    @Test
    public void aBusyConnectionIsNotIdle() throws IOException {
        TcpEndpoint ep = accepted(0L);
        Watcher w = new Watcher();
        ep.setIdleTimeout(1000L, w);
        w.busy = true;
        age(ep, 5000L);
        assertEquals(0, w.expired);
        w.busy = false;
        age(ep, 800L);
        assertEquals("the busy time was not counted", 0, w.expired);
        age(ep, 300L);
        assertEquals(1, w.expired);
    }

    @Test
    public void aProtocolReplacesTheTimeout() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        Watcher w = new Watcher();
        ep.setIdleTimeout(5000L, w);
        age(ep, 4000L);
        assertEquals(0, w.expired);
        assertFalse(ep.isClosing());
        age(ep, 1100L);
        assertEquals(1, w.expired);
    }

    @Test
    public void zeroMeansNoTimeout() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        ep.setIdleTimeout(0L, null);
        age(ep, 3600000L);
        assertFalse(ep.isClosing());
    }

    @Test
    public void touchIdleCountsAsActivity() throws IOException {
        TcpEndpoint ep = accepted(1000L);
        age(ep, 800L);
        ep.touchIdle();
        age(ep, 800L);
        assertFalse(ep.isClosing());
    }

    @Test
    public void aListenerWithNoTimeoutSetsNone() throws IOException {
        TcpEndpoint ep = accepted(0L);
        age(ep, 3600000L);
        assertFalse(ep.isClosing());
    }

    private static TcpEndpoint acceptedPartial(Partial handler, long readMs) throws IOException {
        TcpEndpoint ep = new TcpEndpoint(handler);
        ep.setChannel(new StubSocketChannel(LOCAL, REMOTE));
        ep.setSelectorLoop(new InlineSelectorLoop());
        ep.init();
        Plain listener = new Plain();
        listener.idleTimeoutMs(0L);
        listener.readTimeoutMs(readMs);
        ep.setListener(listener, REMOTE);
        ep.connected();
        // the first bytes have come: the first-byte timeout is over
        read(ep);
        return ep;
    }

    @Test
    public void aTokenThatIsNeverCompletedIsGivenTheReadTimeout() throws IOException {
        TcpEndpoint ep = acceptedPartial(new Partial(), 1000L);
        age(ep, 800L);
        read(ep);
        read(ep);
        ep.checkPartialInput();
        assertFalse("more bytes do not start it again", ep.isClosing());
        ep.advanceClockForTesting(300L);
        ep.checkPartialInput();
        assertTrue("1100 ms after the first of them", ep.isClosing());
    }

    @Test
    public void inputThatIsConsumedStopsTheReadTimeout() throws IOException {
        Partial handler = new Partial();
        TcpEndpoint ep = acceptedPartial(handler, 1000L);
        ep.advanceClockForTesting(800L);
        handler.consumeAll = true;
        read(ep);
        ep.advanceClockForTesting(800L);
        ep.checkPartialInput();
        assertFalse(ep.isClosing());
    }

    @Test
    public void aBusyHandlerIsNotTimedOutOnPartialInput() throws IOException {
        TcpEndpoint ep = acceptedPartial(new Partial(), 1000L);
        Watcher w = new Watcher();
        w.busy = true;
        ep.setIdleTimeout(0L, w);
        ep.advanceClockForTesting(1500L);
        ep.checkPartialInput();
        assertFalse(ep.isClosing());
        assertEquals(0, w.expired);
    }
}
