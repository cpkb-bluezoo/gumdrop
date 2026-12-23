/*
 * DoQListenerTest.java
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

package org.bluezoo.gumdrop.dns;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.junit.Test;

import org.bluezoo.gumdrop.quic.QuicTransportFactory;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/**
 * Tests for {@link DoQListener} Retry-based address validation
 * (RFC 9000 section 8.1.2).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DoQListenerTest {

    @Test
    public void testRequireRetryOffByDefault() {
        DoQListener listener = new DoQListener();
        assertFalse(listener.isRequireRetry());
    }

    @Test
    public void testSetRequireRetry() {
        DoQListener listener = new DoQListener();
        listener.requireRetry(true);
        assertTrue(listener.isRequireRetry());
        listener.requireRetry(false);
        assertFalse(listener.isRequireRetry());
    }

    @Test
    public void testCreateTransportFactoryLeavesRetryToTheEngineByDefault() throws Exception {
        DoQListener listener = new DoQListener();
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertFalse(factory.isRequireRetry());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_LIMIT, factory.getRetryStaleLimit());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_AFTER_MS, factory.getRetryStaleAfterMs());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_HOLD_MS, factory.getRetryHoldMs());
    }

    @Test
    public void testCreateTransportFactoryHonoursRetryOptIn() throws Exception {
        DoQListener listener = new DoQListener();
        listener.requireRetry(true);
        QuicTransportFactory factory = invokeCreateTransportFactory(listener);
        assertTrue(factory.isRequireRetry());
    }

    @Test
    public void testRetryOnDemandSettingsReachTheFactory() throws Exception {
        DoQListener listener = new DoQListener();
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
        DoQListener listener = new DoQListener();
        listener.retryStaleLimit(0);
        assertEquals(0, invokeCreateTransportFactory(listener).getRetryStaleLimit());
    }

    private static QuicTransportFactory invokeCreateTransportFactory(
            DoQListener listener) throws Exception {
        Method method = DoQListener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        return (QuicTransportFactory) method.invoke(listener);
    }

    @Test
    public void disableActiveMigrationReachesTheTransport() throws Exception {
        Method method = DoQListener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        assertFalse(((QuicTransportFactory) method.invoke(new DoQListener())).isDisableActiveMigration());
        DoQListener listener = new DoQListener().disableActiveMigration(true);
        assertTrue(listener.isDisableActiveMigration());
        assertTrue(((QuicTransportFactory) method.invoke(listener)).isDisableActiveMigration());
    }

    @Test
    public void addressTokenOptionsReachTheTransport() throws Exception {
        Method method = DoQListener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        DoQListener listener = new DoQListener().newTokenLifetimeMs(5000);
        assertEquals(5000, ((QuicTransportFactory) method.invoke(listener)).getNewTokenLifetimeMs());
        MemoryFileSystem files = MemoryFileSystem.create();
        java.nio.file.Path keyFile = files.getPath("token.key");
        java.nio.file.Files.write(keyFile, new byte[5]);
        listener = new DoQListener().addressTokenKeyFile(keyFile);
        try {
            method.invoke(listener);
            fail("a short key was accepted");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            assertTrue(expected.getCause() instanceof IllegalArgumentException);
        }
    }

    @Test
    public void pathMtuDiscoveryCanBeTurnedOff() throws Exception {
        Method method = DoQListener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        assertTrue(((QuicTransportFactory) method.invoke(new DoQListener())).isPathMtuDiscoveryEnabled());
        DoQListener listener = new DoQListener().pathMtuDiscovery(false);
        assertFalse(((QuicTransportFactory) method.invoke(listener)).isPathMtuDiscoveryEnabled());
    }

    @Test
    public void congestionControlIsChosenByName() throws Exception {
        Method method = DoQListener.class.getDeclaredMethod("createTransportFactory");
        method.setAccessible(true);
        QuicTransportFactory factory = (QuicTransportFactory) method.invoke(new DoQListener());
        assertEquals(QuicTransportFactory.CC_CUBIC, factory.getCongestionControl());
        factory = (QuicTransportFactory) method.invoke(new DoQListener().congestionControl("bbr"));
        assertEquals(QuicTransportFactory.CC_BBR, factory.getCongestionControl());
        factory = (QuicTransportFactory) method.invoke(new DoQListener().congestionControl("reno"));
        assertEquals(QuicTransportFactory.CC_RENO, factory.getCongestionControl());
        // an unknown name fails when the listener starts
        try {
            method.invoke(new DoQListener().congestionControl("vegas"));
            fail("unknown algorithm accepted");
        } catch (InvocationTargetException expected) {
            assertTrue(expected.getCause().getMessage().contains("vegas"));
        }
    }
}
