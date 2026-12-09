/*
 * TcpEndpointUpgradeInputTest.java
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
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.testsupport.InlineSelectorLoop;
import org.bluezoo.gumdrop.tls.HandshakeConfig;
import org.bluezoo.gumdrop.tls.HandshakeRole;
import org.junit.Test;

/**
 * Plaintext that arrives in the same read as the command that starts TLS
 * (STARTTLS, STLS, AUTH TLS) must never reach the protocol handler: an
 * attacker on the path could otherwise slip commands in, to be run as if
 * they had been sent over the protected connection.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TcpEndpointUpgradeInputTest {

    /** A line protocol that upgrades on "AUTH TLS", reading a whole buffer as a lexer does. */
    private static final class LineHandler implements ProtocolHandler {
        TcpEndpoint endpoint;
        final List<String> lines = new ArrayList<String>();

        @Override
        public void receive(ByteBuffer data) {
            while (data.hasRemaining()) {
                int start = data.position();
                int end = start;
                while (end < data.limit() && data.get(end) != '\n') {
                    end++;
                }
                if (end >= data.limit()) {
                    return; // incomplete line
                }
                byte[] b = new byte[end - start];
                data.get(b);
                data.get(); // the newline
                String line = new String(b, StandardCharsets.US_ASCII);
                lines.add(line);
                if (line.equals("AUTH TLS")) {
                    try {
                        endpoint.startTLS();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }

        @Override public void connected(Endpoint ep) { }
        @Override public void securityEstablished(SecurityInfo info) { }
        @Override public void disconnected() { }
        @Override public void error(Exception cause) { }
    }

    private static List<String> feed(String wire) throws IOException {
        LineHandler h = new LineHandler();
        HandshakeConfig cfg = new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices());
        TcpEndpoint ep = new TcpEndpoint(h, cfg, false);
        h.endpoint = ep;
        ep.setSelectorLoop(new InlineSelectorLoop());
        ep.init();
        ByteBuffer in = ep.prepareNetInForRead();
        in.put(wire.getBytes(StandardCharsets.US_ASCII));
        in.flip();
        ep.processInbound();
        assertTrue(ep.isSecure());
        return h.lines;
    }

    @Test
    public void commandsSentAfterTheUpgradeCommandAreDropped() throws IOException {
        List<String> lines = feed("AUTH TLS\nUSER mallory\nPASS secret\n");
        assertEquals("[AUTH TLS]", lines.toString());
    }

    @Test
    public void theUpgradeCommandAloneIsDelivered() throws IOException {
        assertEquals("[AUTH TLS]", feed("AUTH TLS\n").toString());
    }
}
