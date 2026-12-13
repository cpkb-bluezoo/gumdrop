/*
 * WebSocketConnectionTest.java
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

package org.bluezoo.gumdrop.websocket;

import org.junit.Test;
import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for {@link WebSocketConnection} - RFC 6455.
 * Covers close code validation (section 7.4), maximum message size enforcement
 * (section 7.4.1 code 1009), and RSV bit validation with extensions (section 9).
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class WebSocketConnectionTest {

    // -- Test infrastructure --

    /**
     * Converts hand-built unmasked frames into the masked form a client
     * must send (RFC 6455 section 5.3), which a server-mode connection now
     * requires.
     */
    private static ByteBuffer masked(ByteBuffer unmasked) {
        byte[] in = new byte[unmasked.remaining()];
        unmasked.duplicate().get(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] key = {0x12, 0x34, 0x56, 0x78};
        int i = 0;
        while (i < in.length) {
            out.write(in[i]);
            int len7 = in[i + 1] & 0x7f;
            int hdr = 2;
            long len = len7;
            if (len7 == 126) {
                len = ((in[i + 2] & 0xff) << 8) | (in[i + 3] & 0xff);
                hdr = 4;
            } else if (len7 == 127) {
                len = 0;
                for (int k = 0; k < 8; k++) {
                    len = (len << 8) | (in[i + 2 + k] & 0xff);
                }
                hdr = 10;
            }
            out.write(in[i + 1] | 0x80);
            out.write(in, i + 2, hdr - 2);
            out.write(key, 0, 4);
            // Some tests declare a payload length larger than the bytes
            // supplied; mask only what is present.
            int present = (int) Math.min(len, in.length - i - hdr);
            for (int k = 0; k < present; k++) {
                out.write(in[i + hdr + k] ^ key[k % 4]);
            }
            i += hdr + present;
        }
        return ByteBuffer.wrap(out.toByteArray());
    }


    @Test
    public void aMessageIsRefusedWhileTheTransportIsNotReady() throws Exception {
        TestConnection connection = new TestConnection();
        connection.openConnection();
        connection.ready = false;
        assertFalse(connection.isReady());
        try {
            connection.sendText("no room");
            fail("expected a refusal");
        } catch (IllegalStateException expected) {
        }
        assertTrue(connection.sentFrames.isEmpty());

        connection.sendPing(null);   // control frames are not held back
        assertEquals(1, connection.sentFrames.size());
    }

    // -- permessage-deflate (RFC 7692) --

    private static PerMessageDeflateExtension serverDeflate() {
        PerMessageDeflateExtension server = new PerMessageDeflateExtension();
        server.acceptOffer(new java.util.HashMap<String, String>());
        return server;
    }

    private static PerMessageDeflateExtension clientDeflate() {
        PerMessageDeflateExtension client = new PerMessageDeflateExtension();
        client.acceptResponse(new java.util.HashMap<String, String>());
        return client;
    }

    @Test
    public void anEmptyMessageSurvivesCompression() throws IOException {
        PerMessageDeflateExtension client = clientDeflate();
        PerMessageDeflateExtension server = serverDeflate();
        byte[] text = "after".getBytes("US-ASCII");

        assertEquals(0, server.decode(client.encode(new byte[0])).length);
        assertEquals(0, server.decode(client.encode(new byte[0])).length);
        assertArrayEquals(text, server.decode(client.encode(text)));
    }

    private TestConnection compressedMessage(long limit, byte[] message) throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(limit);
        conn.setExtensions(java.util.Collections.<WebSocketExtension>singletonList(serverDeflate()));
        ByteBuffer frame = new WebSocketFrame(WebSocketFrame.OPCODE_BINARY,
                clientDeflate().encode(message), true, true).encode();
        conn.processIncomingData(frame);
        return conn;
    }

    @Test
    public void aCompressedMessageMayBeAsLargeAsAnyOther() throws IOException {
        TestConnection conn = compressedMessage(
                WebSocketConnection.DEFAULT_MAX_MESSAGE_SIZE, new byte[5 * 1024 * 1024]);
        assertNotNull(conn.lastBinaryMessage);
        assertEquals(5 * 1024 * 1024, conn.lastBinaryMessage.remaining());
    }

    @Test
    public void aCompressedMessageOverTheLimitIsRefused() throws IOException {
        TestConnection conn = compressedMessage(1000, new byte[5000]);
        assertNull(conn.lastBinaryMessage);
        assertNotNull(conn.lastError);
    }

    private static class TestConnection extends WebSocketConnection {
        String lastTextMessage;
        ByteBuffer lastBinaryMessage;
        int lastCloseCode = -1;
        String lastCloseReason;
        Throwable lastError;
        final List<ByteBuffer> sentFrames = new ArrayList<>();

        boolean ready = true;

        TestConnection() {
            setTransport(new WebSocketTransport() {
                @Override
                public boolean isReady() {
                    return ready;
                }
                
                @Override
                public void onReady(Runnable callback) {
                    callback.run();
                }

                @Override
                public void pauseRead() {
                }

                @Override
                public void resumeRead() {
                }

                @Override
                public void sendFrame(ByteBuffer frameData) {
                    byte[] copy = new byte[frameData.remaining()];
                    frameData.get(copy);
                    sentFrames.add(ByteBuffer.wrap(copy));
                }
                @Override
                public void close(boolean normalClose) { }
            });
        }

        @Override protected void opened() { }
        @Override protected void textMessageReceived(String message) {
            lastTextMessage = message;
        }
        @Override protected void binaryMessageReceived(ByteBuffer data) {
            lastBinaryMessage = data;
        }
        @Override protected void closed(int code, String reason) {
            lastCloseCode = code;
            lastCloseReason = reason;
        }
        @Override protected void error(Throwable cause) {
            lastError = cause;
        }

        void openConnection() {
            notifyConnectionOpen();
        }
    }

    private TestConnection createOpenConnection() {
        TestConnection conn = new TestConnection();
        conn.openConnection();
        return conn;
    }

    private ByteBuffer buildCloseFrame(int code) {
        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.put((byte) 0x88); // FIN + opcode 8 (close)
        buf.put((byte) 0x02); // length 2
        buf.putShort((short) code);
        buf.flip();
        return buf;
    }

    // -- #98: Close Code Validation (RFC 6455 section 7.4) --

    @Test
    public void testValidCloseCode1000() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1000)));
        assertEquals(1000, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode1001() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1001)));
        assertEquals(1001, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode1002() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1002)));
        assertEquals(1002, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode1003() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1003)));
        assertEquals(1003, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode1009() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1009)));
        assertEquals(1009, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode3000PrivateUse() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(3000)));
        assertEquals(3000, conn.lastCloseCode);
    }

    @Test
    public void testValidCloseCode4999PrivateUse() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(4999)));
        assertEquals(4999, conn.lastCloseCode);
    }

    @Test
    public void testInvalidCloseCode1004ReservedTriggersProtocolError() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1004)));
        // Should have sent a close frame with 1002 (protocol error)
        assertTrue("Should have sent a close frame", conn.sentFrames.size() > 0);
        ByteBuffer sent = conn.sentFrames.get(0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(sent);
        assertNotNull(closeFrame);
        assertEquals(WebSocketFrame.OPCODE_CLOSE, closeFrame.getOpcode());
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testInvalidCloseCode1005Reserved() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1005)));
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testInvalidCloseCode1006Reserved() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1006)));
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testInvalidCloseCode1015Reserved() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(1015)));
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testInvalidCloseCode999OutOfRange() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(999)));
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testInvalidCloseCode5000OutOfRange() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(masked(buildCloseFrame(5000)));
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    // -- #97: Maximum Message Size (RFC 6455 section 7.4.1, code 1009) --

    @Test
    public void testOversizedDeclaredLengthClosesWith1009() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(10);

        // Header only: claims 4096-byte payload without sending body bytes
        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.put((byte) 0x81); // FIN + text
        buf.put((byte) 126);
        buf.putShort((short) 4096);
        buf.flip();

        conn.processIncomingData(masked(buf));

        assertNull(conn.lastTextMessage);
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1009, closeFrame.getCloseCode());
    }

    @Test
    public void testOversizedPingClosesWithProtocolError() throws IOException {
        TestConnection conn = createOpenConnection();

        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.put((byte) 0x89); // FIN + ping
        buf.put((byte) 126);
        buf.putShort((short) 200);
        buf.flip();

        conn.processIncomingData(masked(buf));

        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1002, closeFrame.getCloseCode());
    }

    @Test
    public void testSingleFrameExceedsMaxSize() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(10);

        // Send a text frame larger than 10 bytes
        ByteBuffer buf = ByteBuffer.allocate(20);
        buf.put((byte) 0x81); // FIN + text
        buf.put((byte) 0x0F); // length 15
        buf.put("123456789012345".getBytes(StandardCharsets.UTF_8));
        buf.flip();

        conn.processIncomingData(masked(buf));

        assertNull("Message should not be delivered", conn.lastTextMessage);
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1009, closeFrame.getCloseCode());
    }

    @Test
    public void testFragmentedMessageExceedsMaxSize() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(10);

        // First fragment: 6 bytes (under limit)
        ByteBuffer frag1 = ByteBuffer.allocate(8);
        frag1.put((byte) 0x01); // not FIN, text opcode
        frag1.put((byte) 0x06); // length 6
        frag1.put("abcdef".getBytes(StandardCharsets.UTF_8));
        frag1.flip();

        conn.processIncomingData(masked(frag1));
        assertNull("Should not deliver yet", conn.lastTextMessage);

        // Second fragment: 6 bytes (total 12 > limit)
        ByteBuffer frag2 = ByteBuffer.allocate(8);
        frag2.put((byte) 0x80); // FIN, continuation
        frag2.put((byte) 0x06); // length 6
        frag2.put("ghijkl".getBytes(StandardCharsets.UTF_8));
        frag2.flip();

        conn.processIncomingData(masked(frag2));

        assertNull("Message should not be delivered", conn.lastTextMessage);
        assertTrue(conn.sentFrames.size() > 0);
        WebSocketFrame closeFrame = WebSocketFrame.parse(conn.sentFrames.get(0));
        assertEquals(1009, closeFrame.getCloseCode());
    }

    @Test
    public void testMessageUnderMaxSizeDelivered() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(100);

        ByteBuffer buf = ByteBuffer.allocate(10);
        buf.put((byte) 0x81); // FIN + text
        buf.put((byte) 0x05); // length 5
        buf.put("hello".getBytes(StandardCharsets.UTF_8));
        buf.flip();

        conn.processIncomingData(masked(buf));
        assertEquals("hello", conn.lastTextMessage);
    }

    @Test
    public void testZeroMaxSizeMeansUnlimited() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.setMaxMessageSize(0);

        byte[] bigPayload = new byte[10000];
        java.util.Arrays.fill(bigPayload, (byte) 'x');

        ByteBuffer buf = ByteBuffer.allocate(10006);
        buf.put((byte) 0x81); // FIN + text
        buf.put((byte) 126); // 16-bit length follows
        buf.putShort((short) 10000);
        buf.put(bigPayload);
        buf.flip();

        conn.processIncomingData(masked(buf));
        assertNotNull(conn.lastTextMessage);
        assertEquals(10000, conn.lastTextMessage.length());
    }

    // -- RSV bit validation with extensions (section 5.2, section 9) --

    @Test
    public void testRsv1RejectedWithoutExtension() throws IOException {
        TestConnection conn = createOpenConnection();

        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.put((byte) 0xC1); // FIN=1, RSV1=1, opcode=text
        buf.put((byte) 0x01); // length 1
        buf.put((byte) 'a');
        buf.flip();

        conn.processIncomingData(masked(buf));
        // Should close with protocol error
        assertNull(conn.lastTextMessage);
        assertTrue(conn.sentFrames.size() > 0);
    }

    @Test
    public void testRsv1AcceptedWithExtension() throws IOException {
        TestConnection conn = createOpenConnection();

        // Create a stub extension that uses RSV1
        List<WebSocketExtension> exts = new ArrayList<>();
        exts.add(new StubExtension(true, false, false));
        conn.setExtensions(exts);

        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.put((byte) 0xC1); // FIN=1, RSV1=1, opcode=text
        buf.put((byte) 0x01); // length 1
        buf.put((byte) 'a');
        buf.flip();

        conn.processIncomingData(masked(buf));
        assertEquals("a", conn.lastTextMessage);
    }

    // -- Stub extension for testing --

    private static class StubExtension implements WebSocketExtension {
        private final boolean rsv1, rsv2, rsv3;

        StubExtension(boolean rsv1, boolean rsv2, boolean rsv3) {
            this.rsv1 = rsv1;
            this.rsv2 = rsv2;
            this.rsv3 = rsv3;
        }

        @Override public String getName() { return "stub"; }
        @Override public boolean usesRsv1() { return rsv1; }
        @Override public boolean usesRsv2() { return rsv2; }
        @Override public boolean usesRsv3() { return rsv3; }
        @Override public java.util.Map<String, String> acceptOffer(java.util.Map<String, String> p) { return p; }
        @Override public java.util.Map<String, String> generateOffer() { return new java.util.LinkedHashMap<>(); }
        @Override public boolean acceptResponse(java.util.Map<String, String> p) { return true; }
        @Override public byte[] encode(byte[] payload) { return payload; }
        @Override public byte[] decode(byte[] payload) { return payload; }
        @Override public void close() { }
    }

    // -- RFC 6455 section 5.1 masking direction --

    @Test
    public void testServerRejectsUnmaskedClientFrame() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(
                WebSocketFrame.createTextFrame("hi", false).encode());
        assertNull(conn.lastTextMessage);
        assertNotNull(conn.lastError);
        assertFalse(conn.isOpen());
    }

    @Test
    public void testServerAcceptsMaskedClientFrame() throws IOException {
        TestConnection conn = createOpenConnection();
        conn.processIncomingData(
                WebSocketFrame.createTextFrame("hi", true).encode());
        assertEquals("hi", conn.lastTextMessage);
        assertNull(conn.lastError);
    }

    @Test
    public void testClientRejectsMaskedServerFrame() throws IOException {
        TestConnection conn = new TestConnection();
        conn.setClientMode(true);
        conn.openConnection();
        conn.processIncomingData(
                WebSocketFrame.createTextFrame("hi", true).encode());
        assertNull(conn.lastTextMessage);
        assertNotNull(conn.lastError);
        assertFalse(conn.isOpen());
    }

    @Test
    public void testClientAcceptsUnmaskedServerFrame() throws IOException {
        TestConnection conn = new TestConnection();
        conn.setClientMode(true);
        conn.openConnection();
        conn.processIncomingData(
                WebSocketFrame.createTextFrame("hi", false).encode());
        assertEquals("hi", conn.lastTextMessage);
        assertNull(conn.lastError);
    }
}
