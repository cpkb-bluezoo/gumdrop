/*
 * HTTP3ListenerTest.java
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

package org.bluezoo.gumdrop.http.h3;

import java.lang.reflect.Field;

import org.junit.Test;
import org.bluezoo.gumdrop.quic.QuicTransportFactory;

import static org.junit.Assert.*;

/**
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HTTP3ListenerTest {

    @Test
    public void testDefaultQuicParameters() throws Exception {
        Http3Listener listener = new Http3Listener();

        assertEquals(-1L, getField(listener, "quicMaxIdleTimeout"));
        assertEquals(-1L, getField(listener, "quicMaxData"));
        assertEquals(-1L, getField(listener, "quicMaxStreamDataBidiLocal"));
        assertEquals(-1L, getField(listener, "quicMaxStreamDataBidiRemote"));
        assertEquals(-1L, getField(listener, "quicMaxStreamDataUni"));
        assertEquals(-1L, getField(listener, "quicMaxStreamsBidi"));
        assertEquals(-1L, getField(listener, "quicMaxStreamsUni"));
    }

    @Test
    public void testSetQuicMaxIdleTimeout() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxIdleTimeout(60000);
        assertEquals(60000L, getField(listener, "quicMaxIdleTimeout"));
    }

    @Test
    public void testSetQuicMaxData() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxData(10_000_000);
        assertEquals(10_000_000L, getField(listener, "quicMaxData"));
    }

    @Test
    public void testSetQuicMaxStreamDataBidiLocal() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxStreamDataBidiLocal(1_000_000);
        assertEquals(1_000_000L, getField(listener, "quicMaxStreamDataBidiLocal"));
    }

    @Test
    public void testSetQuicMaxStreamDataBidiRemote() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxStreamDataBidiRemote(2_000_000);
        assertEquals(2_000_000L, getField(listener, "quicMaxStreamDataBidiRemote"));
    }

    @Test
    public void testSetQuicMaxStreamDataUni() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxStreamDataUni(500_000);
        assertEquals(500_000L, getField(listener, "quicMaxStreamDataUni"));
    }

    @Test
    public void testSetQuicMaxStreamsBidi() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxStreamsBidi(128);
        assertEquals(128L, getField(listener, "quicMaxStreamsBidi"));
    }

    @Test
    public void testSetQuicMaxStreamsUni() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicMaxStreamsUni(64);
        assertEquals(64L, getField(listener, "quicMaxStreamsUni"));
    }

    @Test
    public void testDefaultPort() {
        Http3Listener listener = new Http3Listener();
        assertEquals(-1, listener.getPort());
    }

    @Test
    public void testSetPort() {
        Http3Listener listener = new Http3Listener();
        listener.port(8443);
        assertEquals(8443, listener.getPort());
    }

    @Test
    public void testRequireRetryOffByDefault() {
        Http3Listener listener = new Http3Listener();
        assertFalse(listener.isRequireRetry());
    }

    @Test
    public void testSetRequireRetry() {
        Http3Listener listener = new Http3Listener();
        listener.requireRetry(true);
        assertTrue(listener.isRequireRetry());
        listener.requireRetry(false);
        assertFalse(listener.isRequireRetry());
    }

    @Test
    public void testCreateTransportFactoryLeavesRetryToTheEngineByDefault() throws Exception {
        Http3Listener listener = new Http3Listener();
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertFalse(factory.isRequireRetry());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_LIMIT, factory.getRetryStaleLimit());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_AFTER_MS, factory.getRetryStaleAfterMs());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_HOLD_MS, factory.getRetryHoldMs());
    }

    @Test
    public void testCreateTransportFactoryHonoursRetryOptIn() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.requireRetry(true);
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertTrue(factory.isRequireRetry());
    }

    @Test
    public void testQuicLbRequiresRetryUnlessToldOtherwise() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.quicLb(1, new byte[] {1, 2, 3}, 8, new byte[16], false);
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertTrue("the first Initial of a balanced server must make no state", factory.isRequireRetry());
    }

    @Test
    public void testRetryOnDemandSettingsReachTheFactory() throws Exception {
        Http3Listener listener = new Http3Listener();
        assertSame(listener, listener.retryStaleLimit(7));
        assertSame(listener, listener.retryStaleAfterMs(1500L));
        assertSame(listener, listener.retryHoldMs(9000L));
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertEquals(7, factory.getRetryStaleLimit());
        assertEquals(1500L, factory.getRetryStaleAfterMs());
        assertEquals(9000L, factory.getRetryHoldMs());
    }

    @Test
    public void testZeroStaleLimitReachesTheFactory() throws Exception {
        Http3Listener listener = new Http3Listener();
        listener.retryStaleLimit(0);
        assertEquals(0, invokeCreateTransportFactory(listener).getRetryStaleLimit());
    }

    private static QuicTransportFactory invokeCreateTransportFactory(
            Http3Listener listener) throws Exception {
        java.lang.reflect.Method method =
                Http3Listener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        return (QuicTransportFactory) method.invoke(listener);
    }

    private long getField(Http3Listener listener, String name) throws Exception {
        Field f = Http3Listener.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getLong(listener);
    }
}
