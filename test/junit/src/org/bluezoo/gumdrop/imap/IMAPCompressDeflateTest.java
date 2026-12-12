/*
 * IMAPCompressDeflateTest.java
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

package org.bluezoo.gumdrop.imap;

import org.bluezoo.gumdrop.auth.SynchronousRealm;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;

import org.junit.Test;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.zip.DataFormatException;

/**
 * Server-side RFC 4978 COMPRESS DEFLATE negotiation and compressed NOOP.
  * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class IMAPCompressDeflateTest {

    @Test(timeout = 10000)
    public void testCompressDeflateThenNoop() throws Exception {
        ImapListener listener = new ImapListener();
        listener.realm(new AcceptingRealm());
        listener.allowPlaintextLogin(true);

        ImapProtocolHandler handler = new ImapProtocolHandler(listener);
        RecordingStubEndpoint endpoint = new RecordingStubEndpoint(143);
        handler.connected(endpoint);

        endpoint.clearResponses();
        sendPlain(handler, "a1 LOGIN user pass");
        endpoint.awaitLineContaining("a1 OK");

        endpoint.clearResponses();
        sendPlain(handler, "c1 COMPRESS DEFLATE");
        endpoint.awaitLineContaining("c1 OK");
        assertTrue(endpoint.findLineContaining("c1 OK").contains("DEFLATE active"));

        final ImapDeflateLayer clientDeflate = new ImapDeflateLayer();
        endpoint.setSendFilter(new RecordingStubEndpoint.SendFilter() {
            @Override
            public byte[] filter(byte[] outbound) {
                try {
                    return InflatedBytes.of(clientDeflate, ByteBuffer.wrap(outbound));
                } catch (DataFormatException e) {
                    fail("failed to inflate server response: " + e.getMessage());
                    return outbound;
                }
            }
        });

        endpoint.clearResponses();
        sendCompressed(handler, clientDeflate, "c2 NOOP");
        endpoint.awaitLineContaining("c2 OK");

        endpoint.clearResponses();
        sendCompressed(handler, clientDeflate, "c3 CAPABILITY");
        endpoint.awaitLineContaining("c3 OK");
        String capLine = endpoint.findLineContaining("* CAPABILITY");
        assertFalse("COMPRESS=DEFLATE must disappear after negotiation",
                capLine.contains("COMPRESS=DEFLATE"));

        clientDeflate.close();
    }

    @Test(timeout = 10000)
    public void aCommandSplitAcrossCompressedWritesIsOneCommand() throws Exception {
        ImapListener listener = new ImapListener();
        listener.realm(new AcceptingRealm());
        listener.allowPlaintextLogin(true);
        ImapProtocolHandler handler = new ImapProtocolHandler(listener);
        RecordingStubEndpoint endpoint = new RecordingStubEndpoint(143);
        handler.connected(endpoint);
        sendPlain(handler, "a1 LOGIN user pass");
        endpoint.awaitLineContaining("a1 OK");
        sendPlain(handler, "c1 COMPRESS DEFLATE");
        endpoint.awaitLineContaining("c1 OK");

        final ImapDeflateLayer client = new ImapDeflateLayer();
        endpoint.setSendFilter(new RecordingStubEndpoint.SendFilter() {
            @Override
            public byte[] filter(byte[] outbound) {
                try {
                    return InflatedBytes.of(client, ByteBuffer.wrap(outbound));
                } catch (DataFormatException e) {
                    fail("failed to inflate server response: " + e.getMessage());
                    return outbound;
                }
            }
        });

        // Each half is a separate sync-flushed write, as when a client's
        // packets break a line in two.
        endpoint.clearResponses();
        handler.receive(ByteBuffer.wrap(client.compressAndFlush(
                "tag".getBytes(StandardCharsets.US_ASCII))));
        handler.receive(ByteBuffer.wrap(client.compressAndFlush(
                "9 NOOP\r\n".getBytes(StandardCharsets.US_ASCII))));
        endpoint.awaitLineContaining("tag9 OK");
        client.close();
    }

    @Test(timeout = 10000)
    public void aFinishedDeflateStreamClosesTheConnection() throws Exception {
        ImapListener listener = new ImapListener();
        listener.realm(new AcceptingRealm());
        listener.allowPlaintextLogin(true);
        ImapProtocolHandler handler = new ImapProtocolHandler(listener);
        RecordingStubEndpoint endpoint = new RecordingStubEndpoint(143);
        handler.connected(endpoint);
        sendPlain(handler, "a1 LOGIN user pass");
        endpoint.awaitLineContaining("a1 OK");
        sendPlain(handler, "c1 COMPRESS DEFLATE");
        endpoint.awaitLineContaining("c1 OK");

        java.util.zip.Deflater d = new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true);
        d.setInput("c2 NOOP\r\n".getBytes(StandardCharsets.US_ASCII));
        d.finish();
        byte[] buf = new byte[64];
        int n = d.deflate(buf);
        d.end();
        byte[] wire = java.util.Arrays.copyOf(buf, n + 1);
        wire[n] = 0x03;
        handler.receive(ByteBuffer.wrap(wire));
        assertFalse("the connection must be closed, not left spinning",
                endpoint.isOpen());
    }

    private static void sendPlain(org.bluezoo.gumdrop.ProtocolHandler handler,
            String line) {
        byte[] data = (line + "\r\n").getBytes(StandardCharsets.US_ASCII);
        handler.receive(ByteBuffer.wrap(data));
    }

    private static void sendCompressed(org.bluezoo.gumdrop.ProtocolHandler handler,
            ImapDeflateLayer layer, String line) {
        byte[] plain = (line + "\r\n").getBytes(StandardCharsets.US_ASCII);
        handler.receive(ByteBuffer.wrap(layer.compressAndFlush(plain)));
    }

    private static final class AcceptingRealm implements SynchronousRealm {
        private static final Set<SaslMechanism> SUPPORTED =
                Collections.unmodifiableSet(
                        EnumSet.of(SaslMechanism.PLAIN, SaslMechanism.LOGIN));


        @Override
        public Set<SaslMechanism> getSupportedSASLMechanisms() {
            return SUPPORTED;
        }

        @Override
        public boolean passwordMatch(String username, String password) {
            return "user".equals(username) && "pass".equals(password);
        }

        @Override
        public String getDigestHA1(String username, String realmName) {
            return null;
        }


        @Override
        public boolean isUserInRole(String username, String role) {
            return false;
        }
    }
}
