/*
 * DnsServerHeadStartTest.java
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

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Asking the next server early, and remembering one that said nothing.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DnsServerHeadStartTest {

    @Before
    @After
    public void forget() {
        DnsServerCapabilityCache.clear();
        DnsFallbackHealth.reset();
    }

    @Test
    public void aConfiguredListIsTriedStrictlyInOrder() throws Exception {
        Resolver r = twoServers();
        r.ask("one.example.");
        assertTrue(r.first().delays.toString(), !r.first().delays.contains(Long.valueOf(750)));
        assertEquals(0, r.second().sent);
        r.close();
    }

    @Test
    public void aHeadStartAsksTheNextServerWithoutGivingUpOnTheFirst() throws Exception {
        Resolver r = twoServers();
        r.serverHeadStartMs(750);
        r.ask("one.example.");
        r.first().fire(750);
        assertEquals(1, r.second().sent);
        assertTrue(r.errors.isEmpty());
        r.close();
    }

    @Test
    public void aServerThatStayedSilentIsNotStartedWithForAWhile() throws Exception {
        Resolver r = twoServers();
        r.serverHeadStartMs(750);
        r.ask("one.example.");
        r.first().fire(750);
        r.second().answer();

        r.ask("two.example.");
        assertEquals("starts with the one that answered", 2, r.second().sent);
        assertEquals(1, r.first().sent);

        r.now += 31000;
        r.ask("three.example.");
        assertEquals("then gives the first another chance", 2, r.first().sent);
        r.close();
    }

    @Test
    public void theBuiltInServersHaveAHeadStartByDefault() throws Exception {
        Resolver r = new Resolver();
        r.addWellKnownPublicFallbacks();
        r.open();
        r.ask("one.example.");
        assertTrue(r.first().delays.contains(Long.valueOf(750)));
        r.close();

        Resolver off = new Resolver();
        off.serverHeadStartMs(0);
        off.addWellKnownPublicFallbacks();
        off.open();
        off.ask("one.example.");
        assertTrue(!off.first().delays.contains(Long.valueOf(750)));
        off.close();
    }

    private static Resolver twoServers() throws Exception {
        Resolver r = new Resolver();
        r.addServer("203.0.113.1");
        r.addServer("203.0.113.2");
        r.open();
        return r;
    }

    private static final class Resolver extends DnsResolver {
        final List<Transport> opened = new ArrayList<Transport>();
        final List<String> errors = new ArrayList<String>();
        long now = 1000000L;

        Transport first() {
            return opened.get(0);
        }

        Transport second() {
            return opened.get(1);
        }

        void ask(String name) {
            query(name, DnsType.A, new DnsQueryCallback() {
                @Override
                public void onResponse(DnsMessage response) {
                }

                @Override
                public void onError(String error) {
                    errors.add(error);
                }
            });
        }

        @Override
        DnsClientTransport newTransportInstance(DnsTransportType type, DnsServerCapabilities caps) {
            Transport transport = new Transport();
            opened.add(transport);
            return transport;
        }

        @Override
        boolean hostHasGlobalIpv6() {
            return true;
        }

        @Override
        long currentTimeMillis() {
            return now;
        }
    }

    private static final class Transport implements DnsClientTransport {
        DnsClientTransportHandler handler;
        int sent;
        byte[] last;
        final List<Long> delays = new ArrayList<Long>();
        final List<Runnable> timers = new ArrayList<Runnable>();

        void fire(long delay) {
            timers.get(delays.lastIndexOf(Long.valueOf(delay))).run();
        }

        void answer() throws Exception {
            DnsMessage query = DnsMessage.parse(ByteBuffer.wrap(last));
            handler.onReceive(query.createResponse(
                    Collections.<DnsResourceRecord>emptyList()).serialize());
        }

        @Override
        public void open(InetAddress server, int port, SelectorLoop loop,
                         DnsClientTransportHandler handler) {
            this.handler = handler;
        }

        @Override
        public void send(ByteBuffer data) {
            sent++;
            last = new byte[data.remaining()];
            data.duplicate().get(last);
        }

        @Override
        public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
            delays.add(Long.valueOf(delayMs));
            timers.add(callback);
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
