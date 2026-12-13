/*
 * DnsLookupKeepsRuntimeTest.java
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.GumdropConfig;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsType;

/**
 * A lookup in flight postpones the automatic shutdown that the end of the
 * last client connection would otherwise bring.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DnsLookupKeepsRuntimeTest {

    @Test
    public void closingTheResolverEndsTheHold() throws Exception {
        lookupOutlivesTheLastClient(false);
    }

    @Test
    public void aTimedOutLookupEndsTheHold() throws Exception {
        lookupOutlivesTheLastClient(true);
    }

    private void lookupOutlivesTheLastClient(boolean timeOut) throws Exception {
        Gumdrop gumdrop = Gumdrop.boot(GumdropConfig.create().drainTimeoutMs(0));
        TcpTransportFactory factory = new TcpTransportFactory();
        DnsResolver resolver = new DnsResolver();
        try {
            resolver.selectorLoop(gumdrop.nextWorkerLoop());
            SilentTransport transport = new SilentTransport();
            resolver.transport(transport);
            resolver.addServer("192.0.2.1");
            resolver.open();
            ClientEndpoint other = new ClientEndpoint(factory, "localhost", 1);
            gumdrop.addClient(other);
            resolver.query("held.invalid.", DnsType.A, new DnsQueryCallback() {
                @Override
                public void onResponse(DnsMessage response) {
                }

                @Override
                public void onError(String error) {
                }
            });

            // the last client goes while the lookup is still unanswered
            gumdrop.removeClient(other);
            ClientEndpoint next = new ClientEndpoint(factory, "localhost", 2);
            // waits for any shutdown that removal decided on
            gumdrop.addClient(next);
            assertTrue("still running", gumdrop.isStarted());
            gumdrop.removeClient(next);

            if (timeOut) {
                gumdrop.nextWorkerLoop().invokeLater(transport.timer);
            } else {
                resolver.close(); // fails the lookup
            }
            gumdrop.awaitShutdown();
            assertFalse("and then stops", gumdrop.isStarted());
        } finally {
            if (gumdrop.isStarted()) {
                gumdrop.shutdown();
            }
        }
    }

    @Test
    public void shutdownFailsALookupStillInFlight() throws Exception {
        Gumdrop gumdrop = Gumdrop.boot(GumdropConfig.create().drainTimeoutMs(0));
        DnsResolver resolver = new DnsResolver();
        final List<String> errors = Collections.synchronizedList(new ArrayList<String>());
        try {
            resolver.selectorLoop(gumdrop.nextWorkerLoop());
            resolver.transport(new SilentTransport());
            resolver.addServer("192.0.2.1");
            resolver.open();
            resolver.query("unanswered.invalid.", DnsType.A, new DnsQueryCallback() {
                @Override
                public void onResponse(DnsMessage response) {
                }

                @Override
                public void onError(String error) {
                    errors.add(error);
                }
            });
            gumdrop.shutdown();
            assertEquals("told once, before shutdown returns", 1, errors.size());
            resolver.close();
            assertEquals("and not again", 1, errors.size());
        } finally {
            if (gumdrop.isStarted()) {
                gumdrop.shutdown();
            }
        }
    }

    @Test
    public void releasingOneHoldTwiceDoesNotReleaseAnother() throws Exception {
        Gumdrop gumdrop = Gumdrop.boot(GumdropConfig.create().drainTimeoutMs(0));
        TcpTransportFactory factory = new TcpTransportFactory();
        try {
            Gumdrop.Hold mine = gumdrop.hold(null);
            Gumdrop.Hold theirs = gumdrop.hold(null);
            ClientEndpoint only = new ClientEndpoint(factory, "localhost", 1);
            gumdrop.addClient(only);
            gumdrop.removeClient(only);
            mine.release();
            mine.release();
            assertStillRunning(gumdrop, factory);
            theirs.release();
            gumdrop.awaitShutdown();
            assertFalse(gumdrop.isStarted());
        } finally {
            if (gumdrop.isStarted()) {
                gumdrop.shutdown();
            }
        }
    }

    @Test
    public void shutdownIsNotBlockedAndEndsEveryHold() throws Exception {
        Gumdrop gumdrop = Gumdrop.boot(GumdropConfig.create().drainTimeoutMs(0));
        TcpTransportFactory factory = new TcpTransportFactory();
        try {
            Gumdrop.Hold old = gumdrop.hold(null);
            gumdrop.shutdown();
            assertFalse("a hold does not stand in its way", gumdrop.isStarted());

            gumdrop.start();
            Gumdrop.Hold current = gumdrop.hold(null);
            ClientEndpoint only = new ClientEndpoint(factory, "localhost", 1);
            gumdrop.addClient(only);
            gumdrop.removeClient(only);
            old.release(); // from the run that ended: nothing to do with this one
            assertStillRunning(gumdrop, factory);
            current.release();
            gumdrop.awaitShutdown();
            assertFalse(gumdrop.isStarted());
        } finally {
            if (gumdrop.isStarted()) {
                gumdrop.shutdown();
            }
        }
    }

    // Adding a client waits out any shutdown already decided on
    private static void assertStillRunning(Gumdrop gumdrop, TcpTransportFactory factory)
            throws Exception {
        ClientEndpoint probe = new ClientEndpoint(factory, "localhost", 2);
        gumdrop.addClient(probe);
        assertTrue("still running", gumdrop.isStarted());
        gumdrop.removeClient(probe);
    }

    private static final class SilentTransport implements DnsClientTransport {
        private Runnable timer;

        @Override
        public void open(InetAddress server, int port, SelectorLoop loop,
                DnsClientTransportHandler handler) {
        }

        @Override
        public void send(ByteBuffer data) {
        }

        @Override
        public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
            timer = callback;
            return new TimerHandle() {
                @Override
                public void cancel() {
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            };
        }

        @Override
        public void close() {
        }
    }

}
