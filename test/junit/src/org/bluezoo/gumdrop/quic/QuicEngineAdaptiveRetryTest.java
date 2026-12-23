/*
 * QuicEngineAdaptiveRetryTest.java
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

package org.bluezoo.gumdrop.quic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;
import java.text.MessageFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;

import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.telemetry.LogRecord;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.testsupport.RecordingExporter;
import org.junit.After;
import org.junit.Test;

/**
 * A server that does not ask for Retry by default still asks for it while
 * connections that never prove their address pile up, the mark of a flood of
 * Initial packets from forged addresses, and stops once they have gone.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicEngineAdaptiveRetryTest {

    private static final int LIMIT = 5;
    private static final long AFTER_MS = 3000L;
    private static final long HOLD_MS = 30000L;

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    /** A clock the test moves. */
    private static final class FakeClock implements QuicEngine.Clock {
        long now = 1000000L;

        @Override
        public long currentTimeMillis() {
            return now;
        }
    }

    /** Drops every datagram on its way to the client: the address was forged. */
    private static final class Deaf implements QuicLoopback.Filter {
        @Override
        public boolean deliver(boolean toServer, int index, byte[] datagram) {
            return toServer;
        }
    }

    private static final class Setup {
        final QuicLoopback lb;
        final FakeClock clock = new FakeClock();
        final RecordingExporter log = new RecordingExporter();
        final ConnCapture server = new ConnCapture();
        int clients;

        Setup(int limit) throws Exception {
            lb = new QuicLoopback();
            lb.serverFactory.setRetryStaleLimit(limit);
            lb.serverFactory.setRetryStaleAfterMs(AFTER_MS);
            lb.serverFactory.setRetryHoldMs(HOLD_MS);
            lb.serverFactory.setTelemetryConfig(new TelemetryConfig().exporter(log));
            lb.startFactories();
            lb.startServer(server);
            lb.serverEngine.setClock(clock);
        }

        /** A new client at its own address; with {@code forged} nothing comes back to it. */
        ConnCapture client(boolean forged) {
            return client(forged, new InMemoryQuicTokenStore(16));
        }

        /** As {@link #client(boolean)}, holding the tokens of {@code tokens}. */
        ConnCapture client(boolean forged, QuicTokenStore tokens) {
            lb.filter = forged ? new Deaf() : null;
            lb.clientFactory.setTokenStore(tokens);
            lb.clientSource = new InetSocketAddress("127.0.0.1", 52000 + clients++);
            ConnCapture capture = new ConnCapture();
            lb.startClient(null, capture);
            lb.pump();
            return capture;
        }

        /**
         * How many clients the server has sent a Retry to. A ClientHello of
         * several datagrams gets a Retry for each, so the clients are
         * counted and not the packets.
         */
        int retries() {
            return retriedClients(lb);
        }

        Set<QuicConnection> serverConnections() throws Exception {
            Map<?, ?> map = (Map<?, ?>) QuicForger.field(lb.serverEngine, "connections");
            Set<QuicConnection> set = new HashSet<QuicConnection>();
            for (Object o : map.values()) {
                set.add((QuicConnection) o);
            }
            return set;
        }

        void closeAllOnServer() throws Exception {
            for (QuicConnection c : serverConnections()) {
                c.abort();
            }
        }
    }

    private static int retriedClients(QuicLoopback lb) {
        Set<InetSocketAddress> retried = new HashSet<InetSocketAddress>();
        for (int i = 0; i < lb.toClientLog.size(); i++) {
            if (isRetry(lb.toClientLog.get(i))) {
                retried.add(lb.toClientDestinations.get(i));
            }
        }
        return retried.size();
    }

    // RFC 9000 section 17.2 and RFC 9369 section 3.2: the type of a Retry
    // is 3 in version 1 and 0 in version 2.
    private static boolean isRetry(byte[] d) {
        if (d.length < 5 || (d[0] & 0x80) == 0) {
            return false;
        }
        int version = ((d[1] & 0xff) << 24) | ((d[2] & 0xff) << 16) | ((d[3] & 0xff) << 8) | (d[4] & 0xff);
        int type = (d[0] >> 4) & 3;
        return version == 0x6b3343cf ? type == 0 : type == 3;
    }

    @Test
    public void settingsHaveDefaultsAndRefuseNegatives() {
        QuicTransportFactory f = new QuicTransportFactory();
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_LIMIT, f.getRetryStaleLimit());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_STALE_AFTER_MS, f.getRetryStaleAfterMs());
        assertEquals(QuicTransportFactory.DEFAULT_RETRY_HOLD_MS, f.getRetryHoldMs());
        try {
            f.setRetryStaleLimit(-1);
            throw new AssertionError("negative limit accepted");
        } catch (IllegalArgumentException expected) {
            // refused
        }
        try {
            f.setRetryStaleAfterMs(-1L);
            throw new AssertionError("negative age accepted");
        } catch (IllegalArgumentException expected) {
            // refused
        }
        try {
            f.setRetryHoldMs(-1L);
            throw new AssertionError("negative hold accepted");
        } catch (IllegalArgumentException expected) {
            // refused
        }
    }

    @Test
    public void forgedClientsTurnRetryOnAndTheHoldTurnsItOff() throws Exception {
        Setup s = new Setup(LIMIT);

        for (int i = 0; i < LIMIT; i++) {
            s.client(true);
        }
        assertEquals("accepted without a Retry", LIMIT, s.serverConnections().size());
        assertEquals(0, s.retries());
        assertFalse("none is old enough to count", s.lb.serverEngine.isRetryPressured());

        // Counted a second before the age: the first five are not old enough.
        s.clock.now += AFTER_MS - 1000L;
        s.client(true);
        assertEquals("still not old enough", 0, s.retries());
        assertFalse(s.lb.serverEngine.isRetryPressured());

        // Counted again exactly at the age: the first five are stale now,
        // and the next client is asked for a Retry.
        s.clock.now += 1000L;
        s.client(true);
        assertTrue(s.lb.serverEngine.isRetryPressured());
        assertEquals("the new client got a Retry", 1, s.retries());
        List<LogRecord> on = s.log.named("warn.retry_pressure_on");
        assertEquals("switching on is logged once", 1, on.size());
        assertEquals("with the count that did it", LIMIT, on.get(0).getAttributes().get(0).getIntValue());
        assertEquals("and the age that counted", AFTER_MS, on.get(0).getAttributes().get(1).getIntValue());
        assertEquals(0, s.log.named("info.retry_pressure_off").size());

        // A real client is asked, answers it and gets through.
        ConnCapture real = s.client(false);
        assertEquals(2, s.retries());
        assertTrue(real.conn != null && real.conn.isEstablished());
        assertTrue(s.lb.serverEngine.isRetryPressured());

        // A second later the forged connections are still there and are
        // counted again: Retry stays on, the hold starts afresh, and the
        // switching on is not logged a second time.
        s.clock.now += 1000L;
        s.client(true);
        assertEquals("asked again", 3, s.retries());
        assertTrue(s.lb.serverEngine.isRetryPressured());
        assertEquals("not logged again", 1, s.log.named("warn.retry_pressure_on").size());

        // The forged connections go. Retry stays on through the hold, until
        // a second short of it.
        s.closeAllOnServer();
        assertEquals(0, s.serverConnections().size());
        s.clock.now += HOLD_MS - 1000L;
        s.client(false);
        assertEquals("still within the hold", 4, s.retries());
        assertTrue(s.lb.serverEngine.isRetryPressured());
        assertEquals("nothing more is logged", 1, s.log.named("warn.retry_pressure_on").size());
        assertEquals(0, s.log.named("info.retry_pressure_off").size());

        // Then, with the count down for the whole hold, it is off again.
        s.closeAllOnServer();
        s.clock.now += 1000L;
        int before = s.retries();
        ConnCapture after = s.client(false);
        assertEquals("no Retry any more", before, s.retries());
        assertFalse(s.lb.serverEngine.isRetryPressured());
        assertTrue(after.conn != null && after.conn.isEstablished());
        List<LogRecord> off = s.log.named("info.retry_pressure_off");
        assertEquals("switching off is logged once", 1, off.size());
        assertEquals(HOLD_MS, off.get(0).getAttributes().get(0).getIntValue());
        assertEquals(1, s.log.named("warn.retry_pressure_on").size());
    }

    @Test
    public void neverTurnedOnLogsNothing() throws Exception {
        Setup s = new Setup(LIMIT);
        for (int i = 0; i < 3 * LIMIT; i++) {
            s.client(false);
            s.clock.now += 5 * AFTER_MS;
        }
        assertEquals(0, s.log.named("warn.retry_pressure_on").size());
        assertEquals(0, s.log.named("info.retry_pressure_off").size());
    }

    @Test
    public void theLogLinesAreLocalised() {
        String name = "org.bluezoo.gumdrop.quic.L10N";
        ResourceBundle.Control strict =
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);
        ResourceBundle root = ResourceBundle.getBundle(name, Locale.ROOT, strict);
        String[] keys = {"warn.retry_pressure_on", "info.retry_pressure_off"};
        String[] tags = {"fr", "es", "de"};
        for (String key : keys) {
            String base = root.getString(key);
            assertTrue(key + " takes an argument", base.contains("{0}"));
            assertEquals("English is spelled out as well", base,
                    ResourceBundle.getBundle(name, Locale.ENGLISH, strict).getString(key));
            for (String tag : tags) {
                String text = ResourceBundle.getBundle(name, Locale.forLanguageTag(tag), strict).getString(key);
                assertFalse(key + " is translated into " + tag, base.equals(text));
                assertTrue(key + " keeps its arguments in " + tag, text.contains("{0}"));
                assertTrue(key + " formats in " + tag,
                        MessageFormat.format(text, Long.valueOf(42L), Long.valueOf(42L)).contains("42"));
            }
        }
    }

    @Test
    public void clientWithATokenSkipsRetryWhileItIsOn() throws Exception {
        Setup s = new Setup(LIMIT);
        QuicTokenStore tokens = new InMemoryQuicTokenStore(16);
        // A first visit, before anything is wrong, leaves the client a token.
        ConnCapture first = s.client(false, tokens);
        assertTrue(first.conn.isEstablished());
        s.lb.pump();

        for (int i = 0; i < LIMIT; i++) {
            s.client(true);
        }
        s.clock.now += AFTER_MS;
        s.client(true);
        assertTrue(s.lb.serverEngine.isRetryPressured());
        int asked = s.retries();
        assertEquals("the forged client was asked", 1, asked);

        ConnCapture again = s.client(false, tokens);
        assertTrue(again.conn.isEstablished());
        assertEquals("a client with a token is not asked", asked, s.retries());
    }

    @Test
    public void loadOfRealClientsDoesNotTurnRetryOn() throws Exception {
        Setup s = new Setup(LIMIT);
        for (int i = 0; i < 3 * LIMIT; i++) {
            ConnCapture c = s.client(false);
            assertTrue(c.conn != null && c.conn.isEstablished());
            s.clock.now += 5 * AFTER_MS;
        }
        assertEquals(0, s.retries());
        assertFalse(s.lb.serverEngine.isRetryPressured());
    }

    @Test
    public void zeroLimitTurnsItOff() throws Exception {
        Setup s = new Setup(0);
        for (int i = 0; i < 4 * LIMIT; i++) {
            s.client(true);
            s.clock.now += 5 * AFTER_MS;
        }
        assertEquals(0, s.retries());
        assertFalse(s.lb.serverEngine.isRetryPressured());
    }

    @Test
    public void alwaysRequiringRetryIsUnchanged() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.serverFactory.setRequireRetry(true);
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        lb.startServer(server);
        ConnCapture client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();
        assertTrue(client.conn.isEstablished());
        assertEquals(1, retriedClients(lb));
        assertFalse(lb.serverEngine.isRetryPressured());
    }
}
