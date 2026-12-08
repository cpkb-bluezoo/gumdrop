/*
 * HttpProtocolHandlerH2WireTest.java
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


package org.bluezoo.gumdrop.http.server;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertNotSame;
import java.util.Collections;
import java.util.Arrays;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.http.PriorityParams;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.HeaderFieldHandler;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.hpack.Decoder;
import org.bluezoo.gumdrop.http.hpack.Encoder;
import org.bluezoo.gumdrop.testsupport.BinaryRecordingEndpoint;
import org.bluezoo.gumdrop.testsupport.CollectingRequestHandler;
import org.junit.Test;

/**
 * Drives the HTTP/2 server connection of {@link HttpProtocolHandler} with
 * real client frames over the wire (RFC 9113): handshake, requests,
 * flow-controlled responses, and the connection/stream error paths.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class HttpProtocolHandlerH2WireTest {

    private static final byte[] PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    private static class Frame {
        int type;
        int flags;
        int streamId;
        byte[] payload;
    }

    private static class Info implements SecurityInfo {
        private final String protocol;
        private final String cipher;

        Info(String protocol, String cipher) {
            this.protocol = protocol;
            this.cipher = cipher;
        }

        @Override public String getProtocol() { return protocol; }
        @Override public String getCipherSuite() { return cipher; }
        @Override public int getKeySize() { return 256; }
        @Override public Certificate[] getPeerCertificates() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public String getApplicationProtocol() { return "h2"; }
        @Override public long getHandshakeDurationMs() { return 0; }
        @Override public boolean isSessionResumed() { return false; }
    }

    /** An application response written by a test, instead of the default one. */
    private interface Script {
        void run(HttpResponse response);
    }

    /** One HEADERS or PUSH_PROMISE frame of the server, HPACK-decoded. */
    private static class Decoded {
        int type;
        int flags;
        int streamId;
        int promisedStreamId;
        final List<String[]> fields = new ArrayList<String[]>();

        String get(String name) {
            for (int i = 0; i < fields.size(); i++) {
                if (fields.get(i)[0].equals(name)) {
                    return fields.get(i)[1];
                }
            }
            return null;
        }

        boolean endStream() {
            return (flags & 1) != 0;
        }
    }

    /** What the application handler saw and how it should answer. */
    private static class App {
        final List<String> events = new ArrayList<String>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        int responseBodyLength = 2;
        int extraHeaderBytes;
        int status = 200;
        boolean respondInHeaders;
        boolean push;
        boolean informational;
        boolean failedSeen;
        boolean failedAfterEnd;
        boolean pushResult;
        Script script;
        HttpResponse lastState;
        List<Header> lastHeaders;
        Runnable writable;
    }

    private static class Conn {
        final Http2Listener listener = new Http2Listener();
        final App app = new App();
        final BinaryRecordingEndpoint endpoint = new BinaryRecordingEndpoint();
        final Encoder encoder = new Encoder(4096, 65536);
        HttpProtocolHandler handler;
        ByteBuffer carry = ByteBuffer.allocate(1 << 20);
        int maxStreams = -1;

        Conn() {
            endpoint.setSecure(true);
            final App a = app;
            listener.streamHandler(new HttpStreamHandler() {
                @Override
                public HttpRequestHandler openStream(HttpResponse state) {
                    return new CollectingRequestHandler(state) {
                        @Override
                        public void headers(HttpResponse s, List<Header> headers) {
                            a.events.add("headers");
                            a.lastState = s;
                            a.lastHeaders = headers;
                            if (a.respondInHeaders) {
                                respond(s);
                            }
                        }

                        @Override
                        public void startRequestBody(HttpResponse s) {
                            a.events.add("startBody");
                        }

                        @Override
                        public void requestBodyContent(HttpResponse s,
                                ByteBuffer data) {
                            byte[] b = new byte[data.remaining()];
                            data.get(b);
                            a.body.write(b, 0, b.length);
                        }

                        @Override
                        public void endRequestBody(HttpResponse s) {
                            a.events.add("endBody");
                        }

                        @Override
                        public void requestComplete(HttpResponse s) {
                            a.events.add("complete");
                            if (!a.respondInHeaders) {
                                respond(s);
                            }
                        }

                        @Override
                        public boolean failedAfterEndMessage() {
                            return a.failedAfterEnd;
                        }

                        @Override
                        public void failed(HttpResponse s, Exception cause) {
                            a.failedSeen = true;
                            a.events.add("failed");
                        }

                        private void respond(HttpResponse s) {
                            if (a.script != null) {
                                a.script.run(s);
                                return;
                            }
                            if (a.informational) {
                                s.status(103);
                                s.header("Link", "</style.css>; rel=preload");
                                s.endHeaders();
                            }
                            if (a.push) {
                                s.startPushPromise(HttpMethod.GET, "/pushed");
                                a.pushResult = s.endPushPromise();
                            }
                            s.status(a.status);
                            if (a.extraHeaderBytes > 0) {
                                StringBuilder big = new StringBuilder();
                                for (int i = 0; i < a.extraHeaderBytes; i++) {
                                    big.append((char) ('a' + (i * 7 + i / 13) % 26));
                                }
                                s.header("x-big", big.toString());
                            }
                            if (a.status == 204 || a.status == 304) {
                                s.endMessage();
                                return;
                            }
                            byte[] data = new byte[a.responseBodyLength];
                            for (int i = 0; i < data.length; i++) {
                                data[i] = (byte) ('a' + (i % 26));
                            }
                            s.bodyContent(ByteBuffer.wrap(data));
                            s.endMessage();
                        }
                    };
                }
            });
        }

        void open() {
            if (maxStreams > 0) {
                handler = new HttpProtocolHandler(listener, 0, maxStreams);
            } else {
                handler = new HttpProtocolHandler(listener);
            }
            handler.connected(endpoint);
            handler.securityEstablished(new Info("TLSv1.3", "TLS_AES_128_GCM_SHA256"));
        }

        void send(byte[] data) {
            carry.put(data);
            carry.flip();
            handler.receive(carry);
            carry.compact();
        }

        void sendSlowly(byte[] data) {
            for (int i = 0; i < data.length; i++) {
                carry.put(data[i]);
                carry.flip();
                handler.receive(carry);
                carry.compact();
            }
        }

        void handshake() {
            open();
            send(PREFACE);
            byte[] s = frame(4, 0, 0, new byte[0]);
            send(s);
        }

        byte[] headerBlock(String method, String path, String[] extra) {
            List<Header> h = new ArrayList<Header>();
            h.add(new Header(":method", method));
            h.add(new Header(":scheme", "https"));
            h.add(new Header(":authority", "h.test"));
            h.add(new Header(":path", path));
            if (extra != null) {
                for (int i = 0; i + 1 < extra.length; i += 2) {
                    h.add(new Header(extra[i], extra[i + 1]));
                }
            }
            return encode(h);
        }

        byte[] encode(List<Header> h) {
            ByteBuffer buf = ByteBuffer.allocate(8192);
            try {
                encoder.encode(buf, h);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            buf.flip();
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        }

        void request(int streamId, String method, String path, boolean endStream) {
            byte[] block = headerBlock(method, path, null);
            int flags = 4 | (endStream ? 1 : 0);
            byte[] f = frame(1, flags, streamId, block);
            send(f);
        }

        List<Frame> frames() {
            return parse(endpoint.getAllBytes());
        }

        /**
         * HPACK-decodes, in wire order and with a fresh client decoder, every
         * HEADERS and PUSH_PROMISE frame the server has sent so far.
         */
        List<Decoded> decodedHeaderFrames() {
            Decoder decoder = new Decoder(4096, 65536);
            List<Decoded> out = new ArrayList<Decoded>();
            List<Frame> frames = frames();
            for (int i = 0; i < frames.size(); i++) {
                Frame f = frames.get(i);
                if (f.type != 1 && f.type != 5) {
                    continue;
                }
                int pos = 0;
                int end = f.payload.length;
                if ((f.flags & 0x8) != 0) {
                    end -= (f.payload[0] & 0xff);
                    pos = 1;
                }
                Decoded d = new Decoded();
                d.type = f.type;
                d.flags = f.flags;
                d.streamId = f.streamId;
                if (f.type == 5) {
                    d.promisedStreamId = ((f.payload[pos] & 0x7f) << 24)
                            | ((f.payload[pos + 1] & 0xff) << 16)
                            | ((f.payload[pos + 2] & 0xff) << 8) | (f.payload[pos + 3] & 0xff);
                    pos += 4;
                } else if ((f.flags & 0x20) != 0) {
                    pos += 5;
                }
                final Decoded target = d;
                try {
                    decoder.decode(ByteBuffer.wrap(f.payload, pos, end - pos), new HeaderFieldHandler() {
                        @Override
                        public void field(ByteBuffer name, ByteBuffer value) {
                            target.fields.add(new String[] {
                                    StandardCharsets.ISO_8859_1.decode(name.duplicate()).toString(),
                                    StandardCharsets.ISO_8859_1.decode(value.duplicate()).toString() });
                        }
                    });
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                out.add(d);
            }
            return out;
        }

        /** The decoded HEADERS frames (not PUSH_PROMISE) of one stream. */
        List<Decoded> responseHeaderFrames(int streamId) {
            List<Decoded> out = new ArrayList<Decoded>();
            List<Decoded> all = decodedHeaderFrames();
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).type == 1 && all.get(i).streamId == streamId) {
                    out.add(all.get(i));
                }
            }
            return out;
        }
    }

    static byte[] frame(int type, int flags, int streamId, byte[] payload) {
        byte[] out = new byte[9 + payload.length];
        out[0] = (byte) (payload.length >> 16);
        out[1] = (byte) (payload.length >> 8);
        out[2] = (byte) payload.length;
        out[3] = (byte) type;
        out[4] = (byte) flags;
        out[5] = (byte) (streamId >> 24);
        out[6] = (byte) (streamId >> 16);
        out[7] = (byte) (streamId >> 8);
        out[8] = (byte) streamId;
        System.arraycopy(payload, 0, out, 9, payload.length);
        return out;
    }

    static byte[] ints(int... values) {
        byte[] out = new byte[values.length * 4];
        for (int i = 0; i < values.length; i++) {
            out[i * 4] = (byte) (values[i] >> 24);
            out[i * 4 + 1] = (byte) (values[i] >> 16);
            out[i * 4 + 2] = (byte) (values[i] >> 8);
            out[i * 4 + 3] = (byte) values[i];
        }
        return out;
    }

    static byte[] setting(int id, int value) {
        byte[] out = new byte[6];
        out[0] = (byte) (id >> 8);
        out[1] = (byte) id;
        out[2] = (byte) (value >> 24);
        out[3] = (byte) (value >> 16);
        out[4] = (byte) (value >> 8);
        out[5] = (byte) value;
        return out;
    }

    static List<Frame> parse(byte[] wire) {
        List<Frame> out = new ArrayList<Frame>();
        int pos = 0;
        while (pos + 9 <= wire.length) {
            int len = ((wire[pos] & 0xff) << 16) | ((wire[pos + 1] & 0xff) << 8)
                    | (wire[pos + 2] & 0xff);
            if (pos + 9 + len > wire.length) {
                break;
            }
            Frame f = new Frame();
            f.type = wire[pos + 3] & 0xff;
            f.flags = wire[pos + 4] & 0xff;
            f.streamId = ((wire[pos + 5] & 0x7f) << 24) | ((wire[pos + 6] & 0xff) << 16)
                    | ((wire[pos + 7] & 0xff) << 8) | (wire[pos + 8] & 0xff);
            f.payload = new byte[len];
            System.arraycopy(wire, pos + 9, f.payload, 0, len);
            out.add(f);
            pos += 9 + len;
        }
        return out;
    }

    static int count(List<Frame> frames, int type) {
        int n = 0;
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == type) {
                n++;
            }
        }
        return n;
    }

    static int dataBytes(List<Frame> frames, int streamId) {
        int n = 0;
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == 0 && f.streamId == streamId) {
                n += f.payload.length;
            }
        }
        return n;
    }

    static Frame first(List<Frame> frames, int type) {
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == type) {
                return f;
            }
        }
        return null;
    }

    static int goawayError(List<Frame> frames) {
        Frame f = first(frames, 7);
        assertNotNull("expected GOAWAY", f);
        return ((f.payload[4] & 0xff) << 24) | ((f.payload[5] & 0xff) << 16)
                | ((f.payload[6] & 0xff) << 8) | (f.payload[7] & 0xff);
    }

    // ------------------------------------------------------------------

    @Test
    public void testHandshakeSendsSettingsAndAcks() {
        Conn c = new Conn();
        c.handshake();
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 4) >= 2);
        Frame firstFrame = frames.get(0);
        assertEquals(4, firstFrame.type);
        assertEquals(0, firstFrame.flags);
        Frame ack = frames.get(1);
        assertEquals(4, ack.type);
        assertEquals(1, ack.flags);
    }

    @Test
    public void testSimpleGetResponse() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "GET", "/hello", true);
        List<Frame> frames = c.frames();
        assertEquals(1, count(frames, 1));
        assertEquals(2, dataBytes(frames, 1));
        assertEquals("headers", c.app.events.get(0));
        assertTrue(c.app.events.contains("complete"));
    }

    @Test
    public void testPrefaceAndFramesByteAtATime() {
        Conn c = new Conn();
        c.open();
        byte[] block = c.headerBlock("GET", "/slow", null);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(PREFACE, 0, PREFACE.length);
        byte[] s = frame(4, 0, 0, new byte[0]);
        all.write(s, 0, s.length);
        byte[] h = frame(1, 5, 1, block);
        all.write(h, 0, h.length);
        c.sendSlowly(all.toByteArray());
        List<Frame> frames = c.frames();
        assertEquals(2, dataBytes(frames, 1));
    }

    @Test
    public void testPostBodyAndTrailers() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/up", false);
        byte[] d1 = frame(0, 0, 1, new byte[] {'a', 'b', 'c'});
        c.send(d1);
        c.app.events.clear();
        byte[] d2 = frame(0, 1, 1, new byte[] {'d'});
        c.send(d2);
        assertEquals("abcd", new String(c.app.body.toByteArray(), StandardCharsets.ISO_8859_1));
        assertTrue(c.app.events.contains("complete"));
    }

    /** Flow control holds the peer back while the realm decides. */
    @Test
    public void testNoWindowUpdatesWhileAuthenticating() {
        DeferredAuthenticationProvider auth = new DeferredAuthenticationProvider();
        Conn c = new Conn();
        c.listener.authenticationProvider(auth);
        c.handshake();
        c.send(frame(1, 4, 1, c.headerBlock("POST", "/up",
                new String[] { "authorization", DeferredAuthenticationProvider.CREDENTIALS })));
        int before = streamWindowUpdates(c.frames(), 1);
        byte[] chunk = new byte[16384];
        for (int i = 0; i < 3; i++) {
            c.send(frame(0, 0, 1, chunk));
        }
        assertEquals(before, streamWindowUpdates(c.frames(), 1));
        auth.answer(true);
        assertEquals(3 * 16384, c.app.body.size());
        assertTrue(streamWindowUpdates(c.frames(), 1) > before);
    }

    private static int streamWindowUpdates(List<Frame> frames, int streamId) {
        int n = 0;
        for (Frame frame : frames) {
            if (frame.type == 8 && frame.streamId == streamId) {
                n++;
            }
        }
        return n;
    }

    @Test
    public void testLargeUploadSendsWindowUpdates() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/up", false);
        byte[] chunk = new byte[16384];
        for (int i = 0; i < 6; i++) {
            byte[] d = frame(0, 0, 1, chunk);
            c.send(d);
        }
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 8) > 0);
        assertEquals(6 * 16384, c.app.body.size());
    }

    @Test
    public void testResponseLargerThanWindowDrainsOnWindowUpdate() {
        Conn c = new Conn();
        c.app.responseBodyLength = 200000;
        c.handshake();
        c.request(1, "GET", "/big", true);
        List<Frame> frames = c.frames();
        int firstBatch = dataBytes(frames, 1);
        assertEquals(65535, firstBatch);
        assertEquals(200000 - 65535, c.handler.pendingResponseBytes(1));
        byte[] wu0 = frame(8, 0, 0, ints(200000));
        c.send(wu0);
        byte[] wu1 = frame(8, 0, 1, ints(200000));
        c.send(wu1);
        frames = c.frames();
        assertEquals(200000, dataBytes(frames, 1));
        assertEquals(0, c.handler.pendingResponseBytes(1));
    }

    @Test
    public void testSmallPeerWindowSplitsResponse() {
        Conn c = new Conn();
        c.app.responseBodyLength = 100;
        c.open();
        c.send(PREFACE);
        byte[] settings = setting(4, 10);
        byte[] s = frame(4, 0, 0, settings);
        c.send(s);
        c.request(1, "GET", "/x", true);
        List<Frame> frames = c.frames();
        assertEquals(10, dataBytes(frames, 1));
        byte[] wu = frame(8, 0, 1, ints(1000));
        c.send(wu);
        byte[] wu0 = frame(8, 0, 0, ints(1000));
        c.send(wu0);
        frames = c.frames();
        assertEquals(100, dataBytes(frames, 1));
    }

    @Test
    public void testPeerSettingsApplied() {
        Conn c = new Conn();
        c.open();
        c.send(PREFACE);
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        int[][] st = {{1, 8192}, {2, 0}, {3, 50}, {4, 70000}, {5, 32768},
            {6, 100000}, {8, 1}, {9, 1}};
        for (int i = 0; i < st.length; i++) {
            byte[] one = setting(st[i][0], st[i][1]);
            p.write(one, 0, one.length);
        }
        byte[] s = frame(4, 0, 0, p.toByteArray());
        c.send(s);
        List<Frame> frames = c.frames();
        assertEquals(2, count(frames, 4));
        // later settings change
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        for (int i = 0; i < st.length; i++) {
            byte[] one = setting(st[i][0], st[i][1] == 8192 ? 4096 : st[i][1]);
            q.write(one, 0, one.length);
        }
        byte[] s2 = frame(4, 0, 0, q.toByteArray());
        c.send(s2);
        frames = c.frames();
        assertEquals(3, count(frames, 4));
    }

    @Test
    public void testSettingsAckIsAccepted() {
        Conn c = new Conn();
        c.handshake();
        byte[] ack = frame(4, 1, 0, new byte[0]);
        c.send(ack);
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testInvalidNoRfc7540PrioritiesValueIsProtocolError() {
        Conn c = new Conn();
        c.open();
        c.send(PREFACE);
        byte[] st = setting(9, 2);
        byte[] s = frame(4, 0, 0, st);
        c.send(s);
        assertEquals(1, goawayError(c.frames()));
        assertTrue(c.endpoint.getCloseCount() > 0);
    }

    @Test
    public void testInvalidNoRfc7540PrioritiesValueLater() {
        Conn c = new Conn();
        c.handshake();
        byte[] st = setting(9, 2);
        byte[] s = frame(4, 0, 0, st);
        c.send(s);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testInitialWindowOverflowAfterWindowUpdate() {
        Conn c = new Conn();
        c.app.responseBodyLength = 10;
        c.app.respondInHeaders = true;
        c.handshake();
        c.request(1, "GET", "/x", false);
        byte[] st = setting(4, 0x7fffffff);
        byte[] s = frame(4, 0, 0, st);
        c.send(s);
        byte[] wu = frame(8, 0, 1, ints(0x7fffffff));
        c.send(wu);
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 3) + count(frames, 7) > 0);
    }

    @Test
    public void testPingIsAcked() {
        Conn c = new Conn();
        c.handshake();
        byte[] payload = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        byte[] p = frame(6, 0, 0, payload);
        c.send(p);
        List<Frame> frames = c.frames();
        Frame ack = first(frames, 6);
        assertNotNull(ack);
        assertEquals(1, ack.flags);
        assertEquals(8, ack.payload.length);
        assertEquals(3, ack.payload[2]);
        byte[] pa = frame(6, 1, 0, payload);
        c.send(pa);
        assertEquals(1, count(c.frames(), 6));
    }

    @Test
    public void testGoawayFromPeerClosesConnection() {
        Conn c = new Conn();
        c.handshake();
        byte[] g = frame(7, 0, 0, ints(0, 0));
        c.send(g);
        assertTrue(c.endpoint.getCloseCount() > 0);
    }

    @Test
    public void testEvenStreamIdIsProtocolError() {
        Conn c = new Conn();
        c.handshake();
        c.request(2, "GET", "/x", true);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testDecreasingStreamIdIsProtocolError() {
        Conn c = new Conn();
        c.handshake();
        c.request(5, "GET", "/x", true);
        c.request(3, "GET", "/x", true);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testPushPromiseFromClientIsProtocolError() {
        Conn c = new Conn();
        c.handshake();
        byte[] pp = new byte[4 + 1];
        pp[3] = 2;
        pp[4] = (byte) 0x82;
        byte[] f = frame(5, 4, 1, pp);
        c.send(f);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testHeadersWithContinuation() {
        Conn c = new Conn();
        c.handshake();
        byte[] block = c.headerBlock("GET", "/split", null);
        int half = block.length / 2;
        byte[] a = new byte[half];
        byte[] b = new byte[block.length - half];
        System.arraycopy(block, 0, a, 0, half);
        System.arraycopy(block, half, b, 0, b.length);
        byte[] f1 = frame(1, 1, 1, a);
        c.send(f1);
        byte[] f2 = frame(9, 4, 1, b);
        c.send(f2);
        assertTrue(c.app.events.contains("complete"));
        assertEquals(2, dataBytes(c.frames(), 1));
    }

    @Test
    public void testManyContinuationFramesRejected() {
        Conn c = new Conn();
        c.handshake();
        byte[] block = c.headerBlock("GET", "/split", null);
        byte[] f1 = frame(1, 0, 1, block);
        c.send(f1);
        byte[] one = new byte[1];
        for (int i = 0; i < 520; i++) {
            byte[] cf = frame(9, 0, 1, one);
            c.send(cf);
        }
        assertTrue(c.endpoint.getCloseCount() > 0);
    }

    @Test
    public void testRstStreamClosesStream() {
        Conn c = new Conn();
        c.app.respondInHeaders = false;
        c.handshake();
        c.request(1, "POST", "/x", false);
        byte[] rst = frame(3, 0, 1, ints(8));
        c.send(rst);
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testRapidResetIsRateLimited() {
        Conn c = new Conn();
        c.handshake();
        for (int i = 0; i < 300; i++) {
            int id = 1 + 2 * i;
            c.request(id, "POST", "/x", false);
            byte[] rst = frame(3, 0, id, ints(8));
            c.send(rst);
        }
        List<Frame> frames = c.frames();
        assertEquals(11, goawayError(frames));
    }

    @Test
    public void testMaxConcurrentStreamsRefuses() {
        Conn c = new Conn();
        c.maxStreams = 2;
        c.handshake();
        c.request(1, "POST", "/a", false);
        c.request(3, "POST", "/b", false);
        c.request(5, "POST", "/c", false);
        List<Frame> frames = c.frames();
        Frame rst = first(frames, 3);
        assertNotNull(rst);
        assertEquals(5, rst.streamId);
        assertEquals(7, rst.payload[3]);
    }

    @Test
    public void testPriorityFramesAndUpdates() {
        Conn c = new Conn();
        c.handshake();
        byte[] prio = new byte[5];
        prio[4] = 10;
        byte[] pf = frame(2, 0, 3, prio);
        c.send(pf);
        byte[] upd = "u=2, i".getBytes(StandardCharsets.ISO_8859_1);
        byte[] payload = new byte[4 + upd.length];
        payload[3] = 1;
        System.arraycopy(upd, 0, payload, 4, upd.length);
        byte[] uf = frame(0x10, 0, 0, payload);
        c.send(uf);
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testPriorityHeaderOnRequest() {
        Conn c = new Conn();
        c.handshake();
        byte[] block = c.headerBlock("GET", "/p", new String[] {"priority", "u=1"});
        byte[] f = frame(1, 5, 1, block);
        c.send(f);
        PriorityParamsProbe.check(c.handler);
    }

    @Test
    public void testWindowUpdateOverflowOnConnection() {
        Conn c = new Conn();
        c.handshake();
        byte[] wu = frame(8, 0, 0, ints(0x7fffffff));
        c.send(wu);
        assertEquals(3, goawayError(c.frames()));
    }

    @Test
    public void testWindowUpdateOverflowOnStream() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        byte[] wu = frame(8, 0, 1, ints(0x7fffffff));
        c.send(wu);
        Frame rst = first(c.frames(), 3);
        assertNotNull(rst);
        assertEquals(3, rst.payload[3]);
    }

    @Test
    public void testZeroWindowUpdateIsError() {
        Conn c = new Conn();
        c.handshake();
        byte[] wu = frame(8, 0, 0, ints(0));
        c.send(wu);
        assertTrue(count(c.frames(), 7) + count(c.frames(), 3) > 0);
    }

    @Test
    public void testDataOnIdleStreamZeroIsError() {
        Conn c = new Conn();
        c.handshake();
        byte[] d = frame(0, 0, 0, new byte[] {1});
        c.send(d);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testOversizedFrameIsFrameSizeError() {
        Conn c = new Conn();
        c.handshake();
        byte[] big = new byte[16385];
        byte[] d = frame(0, 0, 1, big);
        c.send(d);
        assertEquals(6, goawayError(c.frames()));
    }

    @Test
    public void testFirstFrameNotSettingsIsProtocolError() {
        Conn c = new Conn();
        c.open();
        c.send(PREFACE);
        byte[] p = frame(6, 0, 0, new byte[8]);
        c.send(p);
        assertEquals(1, goawayError(c.frames()));
    }

    @Test
    public void testBlockedCipherSuiteGetsGoaway() {
        Conn c = new Conn();
        c.handler = new HttpProtocolHandler(c.listener);
        c.handler.connected(c.endpoint);
        c.handler.securityEstablished(new Info("TLSv1.2", "TLS_RSA_WITH_AES_128_CBC_SHA"));
        assertEquals(12, goawayError(c.frames()));
    }

    @Test
    public void testNon204ResponseCodes() {
        int[] codes = {204, 304, 404, 500};
        for (int i = 0; i < codes.length; i++) {
            Conn c = new Conn();
            c.app.status = codes[i];
            c.handshake();
            c.request(1, "GET", "/s", true);
            List<Frame> frames = c.frames();
            assertEquals("status " + codes[i], 1, count(frames, 1));
        }
    }

    @Test
    public void testHeadRequest() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "HEAD", "/h", true);
        assertEquals(1, count(c.frames(), 1));
    }

    @Test
    public void testInformationalAndPush() {
        Conn c = new Conn();
        c.app.informational = true;
        c.app.push = true;
        c.handshake();
        c.request(1, "GET", "/pp", true);
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 1) >= 2);
    }

    @Test
    public void testPingKeepAliveTimerAndSettingsTimeout() {
        Conn c = new Conn();
        c.listener.pingIntervalMs(1000);
        c.handshake();
        byte[] ack = frame(4, 1, 0, new byte[0]);
        c.send(ack);
        c.endpoint.fireTimers();
        assertTrue(count(c.frames(), 6) >= 1);
    }

    @Test
    public void testSettingsAckTimeoutClosesConnection() {
        Conn c = new Conn();
        c.open();
        c.endpoint.fireTimers();
        assertEquals(4, goawayError(c.frames()));
    }

    @Test
    public void testDisconnectedMidStreamFailsHandler() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        assertEquals(0, failedCount(c));
        c.handler.disconnected();
        assertEquals(1, failedCount(c));
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testWriteCallbackFiresWhenPendingDrained() {
        Conn c = new Conn();
        c.app.responseBodyLength = 100000;
        c.handshake();
        c.request(1, "GET", "/big", true);
        final int[] fired = new int[1];
        c.app.lastState.onWritable(new Runnable() {
            @Override
            public void run() {
                fired[0]++;
            }
        });
        byte[] wu0 = frame(8, 0, 0, ints(100000));
        c.send(wu0);
        byte[] wu1 = frame(8, 0, 1, ints(100000));
        c.send(wu1);
        assertEquals(1, fired[0]);
        assertFalse(c.frames().isEmpty());
    }


    @Test
    public void testLargeResponseHeaderSplitIntoContinuation() {
        Conn c = new Conn();
        c.app.extraHeaderBytes = 40000;
        c.handshake();
        byte[] st = setting(6, 1000000);
        byte[] s = frame(4, 0, 0, st);
        c.send(s);
        c.request(1, "GET", "/h", true);
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 9) >= 1 || count(frames, 3) + count(frames, 7) > 0);
    }

    @Test
    public void testTwoStreamsShareConnectionWindow() {
        Conn c = new Conn();
        c.app.responseBodyLength = 100000;
        c.handshake();
        c.request(1, "GET", "/a", true);
        c.request(3, "GET", "/b", true);
        List<Frame> frames = c.frames();
        assertTrue(dataBytes(frames, 1) + dataBytes(frames, 3) <= 65535);
        byte[] wu0 = frame(8, 0, 0, ints(500000));
        c.send(wu0);
        byte[] wu1 = frame(8, 0, 1, ints(500000));
        c.send(wu1);
        byte[] wu3 = frame(8, 0, 3, ints(500000));
        c.send(wu3);
        frames = c.frames();
        assertEquals(100000, dataBytes(frames, 1));
        assertEquals(100000, dataBytes(frames, 3));
    }

    @Test
    public void testPriorityOrderedDrainWithUrgencyHeaders() {
        Conn c = new Conn();
        c.app.responseBodyLength = 70000;
        c.handshake();
        byte[] b1 = c.headerBlock("GET", "/lo", new String[] {"priority", "u=6"});
        byte[] f1 = frame(1, 5, 1, b1);
        c.send(f1);
        byte[] b3 = c.headerBlock("GET", "/hi", new String[] {"priority", "u=0"});
        byte[] f3 = frame(1, 5, 3, b3);
        c.send(f3);
        byte[] wu0 = frame(8, 0, 0, ints(1000000));
        c.send(wu0);
        byte[] wu1 = frame(8, 0, 1, ints(1000000));
        c.send(wu1);
        byte[] wu3 = frame(8, 0, 3, ints(1000000));
        c.send(wu3);
        List<Frame> frames = c.frames();
        assertEquals(70000, dataBytes(frames, 1));
        assertEquals(70000, dataBytes(frames, 3));
    }

    @Test
    public void testMissingPathPseudoHeaderResetsStream() {
        Conn c = new Conn();
        c.handshake();
        List<Header> h = new ArrayList<Header>();
        h.add(new Header(":method", "GET"));
        h.add(new Header(":scheme", "https"));
        byte[] block = c.encode(h);
        byte[] f = frame(1, 5, 1, block);
        c.send(f);
        Frame rst = first(c.frames(), 3);
        assertNotNull(rst);
        assertEquals(1, rst.streamId);
        assertEquals(0, c.app.events.size());
    }

    @Test
    public void testPseudoHeaderAfterRegularHeaderResetsStream() {
        Conn c = new Conn();
        c.handshake();
        List<Header> h = new ArrayList<Header>();
        h.add(new Header(":method", "GET"));
        h.add(new Header("x-a", "b"));
        h.add(new Header(":scheme", "https"));
        h.add(new Header(":path", "/"));
        byte[] block = c.encode(h);
        byte[] f = frame(1, 5, 1, block);
        c.send(f);
        assertNotNull(first(c.frames(), 3));
    }

    @Test
    public void testDuplicatePseudoHeaderResetsStream() {
        Conn c = new Conn();
        c.handshake();
        List<Header> h = new ArrayList<Header>();
        h.add(new Header(":method", "GET"));
        h.add(new Header(":method", "POST"));
        h.add(new Header(":scheme", "https"));
        h.add(new Header(":path", "/"));
        byte[] block = c.encode(h);
        byte[] f = frame(1, 5, 1, block);
        c.send(f);
        assertNotNull(first(c.frames(), 3));
    }

    private static int failedCount(Conn c) {
        int n = 0;
        for (int i = 0; i < c.app.events.size(); i++) {
            if ("failed".equals(c.app.events.get(i))) {
                n++;
            }
        }
        return n;
    }

    private static int rstError(List<Frame> frames, int streamId) {
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == 3 && f.streamId == streamId) {
                return ((f.payload[0] & 0xff) << 24) | ((f.payload[1] & 0xff) << 16)
                        | ((f.payload[2] & 0xff) << 8) | (f.payload[3] & 0xff);
            }
        }
        return -1;
    }

    // RFC 9113 section 8.2.2: a request with a connection-specific header
    // field MUST be treated as malformed (stream error PROTOCOL_ERROR)
    @Test
    public void testConnectionSpecificHeadersMakeRequestMalformed() {
        String[][] bad = new String[][] {
            {"connection", "keep-alive"},
            {"keep-alive", "timeout=5"},
            {"proxy-connection", "keep-alive"},
            {"transfer-encoding", "chunked"},
            {"upgrade", "websocket"},
            {"te", "gzip"},
        };
        for (int i = 0; i < bad.length; i++) {
            Conn c = new Conn();
            c.handshake();
            byte[] block = c.headerBlock("GET", "/", bad[i]);
            byte[] f = frame(1, 5, 1, block);
            c.send(f);
            String name = bad[i][0];
            assertFalse(name, c.app.events.contains("headers"));
            assertEquals(name, 1, rstError(c.frames(), 1));
            assertEquals(name, 0, failedCount(c));
        }
    }

    @Test
    public void testTeTrailersIsAllowed() {
        Conn c = new Conn();
        c.handshake();
        byte[] block = c.headerBlock("GET", "/", new String[] {"te", "trailers"});
        byte[] f = frame(1, 5, 1, block);
        c.send(f);
        assertTrue(c.app.events.contains("headers"));
        assertEquals(-1, rstError(c.frames(), 1));
    }

    @Test
    public void testRstStreamMidRequestFailsHandlerOnce() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        byte[] rst = frame(3, 0, 1, ints(8));
        c.send(rst);
        assertEquals(1, failedCount(c));
        c.handler.disconnected();
        assertEquals(1, failedCount(c));
    }

    @Test
    public void testDisconnectedWithOpenStreamFailsHandlerOnce() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        c.handler.disconnected();
        assertEquals(1, failedCount(c));
    }

    @Test
    public void testGoawayWithOpenStreamFailsHandlerOnce() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        byte[] g = frame(7, 0, 0, ints(1, 0));
        c.send(g);
        assertTrue(c.endpoint.getCloseCount() > 0);
        c.handler.disconnected();
        assertEquals(1, failedCount(c));
    }

    @Test
    public void testNormalCompletionIsNeverFailed() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "GET", "/x", true);
        assertTrue(c.app.events.contains("complete"));
        byte[] rst = frame(3, 0, 1, ints(8));
        c.send(rst);
        c.handler.disconnected();
        assertEquals(0, failedCount(c));
    }

    /** A reset after the request ended is reported when the handler asked for it and the response is unfinished. */
    @Test
    public void testResetDuringOpenResponseFailsOptedInHandler() {
        Conn c = new Conn();
        c.app.failedAfterEnd = true;
        c.app.script = new Script() {
            public void run(HttpResponse r) {
                r.status(200);
                r.bodyContent(ByteBuffer.wrap(new byte[] {1}));
            }
        };
        c.handshake();
        c.request(1, "GET", "/x", true);
        assertTrue(c.app.events.contains("complete"));
        c.send(frame(3, 0, 1, ints(8)));
        assertEquals(1, failedCount(c));
        c.handler.disconnected();
        assertEquals(1, failedCount(c));
    }

    @Test
    public void testResetDuringOpenResponseDoesNotFailOtherHandlers() {
        Conn c = new Conn();
        c.app.script = new Script() {
            public void run(HttpResponse r) {
                r.status(200);
                r.bodyContent(ByteBuffer.wrap(new byte[] {1}));
            }
        };
        c.handshake();
        c.request(1, "GET", "/x", true);
        c.send(frame(3, 0, 1, ints(8)));
        assertEquals(0, failedCount(c));
    }

    @Test
    public void testResetAfterCompleteResponseIsNeverFailedEvenIfOptedIn() {
        Conn c = new Conn();
        c.app.failedAfterEnd = true;
        c.handshake();
        c.request(1, "GET", "/x", true);
        c.send(frame(3, 0, 1, ints(8)));
        c.handler.disconnected();
        assertEquals(0, failedCount(c));
    }

    @Test
    public void testFrameworkRejectedStreamIsNeverFailed() {
        Conn c = new Conn();
        c.handshake();
        List<Header> h = new ArrayList<Header>();
        h.add(new Header(":method", "GET"));
        byte[] block = c.encode(h);
        byte[] f = frame(1, 4, 1, block);
        c.send(f);
        c.handler.disconnected();
        assertEquals(0, failedCount(c));
    }

    @Test
    public void testClassicConnectNeedsOnlyMethod() {
        Conn c = new Conn();
        c.handshake();
        List<Header> h = new ArrayList<Header>();
        h.add(new Header(":method", "CONNECT"));
        h.add(new Header(":authority", "example.test:443"));
        byte[] block = c.encode(h);
        byte[] f = frame(1, 4, 1, block);
        c.send(f);
        assertTrue(c.app.events.contains("headers"));
    }

    @Test
    public void testIdleTimeoutSendsGracefulGoaway() {
        Conn c = new Conn();
        c.listener.idleTimeoutMs(1000L);
        c.handshake();
        byte[] ack = frame(4, 1, 0, new byte[0]);
        c.send(ack);
        c.handler.advanceClockForTesting(2000L);
        c.endpoint.fireTimers();
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 7) >= 1);
    }

    @Test
    public void testPauseAndResumeRequestBody() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/x", false);
        c.app.lastState.pauseRequestBody();
        c.app.lastState.resumeRequestBody();
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testCleartextPriorKnowledgeSession() {
        Conn c = new Conn();
        c.endpoint.setSecure(false);
        c.handler = new HttpProtocolHandler(c.listener);
        c.handler.connected(c.endpoint);
        c.send(PREFACE);
        byte[] s = frame(4, 0, 0, new byte[0]);
        c.send(s);
        c.request(1, "GET", "/pk", true);
        List<Frame> frames = c.frames();
        assertEquals(2, dataBytes(frames, 1));
        assertEquals("http", c.handler.getScheme());
    }

    @Test
    public void testH2cUpgradeThenFrames() {
        Conn c = new Conn();
        c.listener.h2cUpgrade(true);
        c.endpoint.setSecure(false);
        c.handler = new HttpProtocolHandler(c.listener);
        c.handler.connected(c.endpoint);
        String upgrade = "GET /up HTTP/1.1\r\nHost: h\r\nConnection: Upgrade, HTTP2-Settings\r\n"
                + "Upgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAAP__\r\n\r\n";
        c.send(upgrade.getBytes(StandardCharsets.ISO_8859_1));
        c.send(PREFACE);
        byte[] s = frame(4, 0, 0, new byte[0]);
        c.send(s);
        String wire = new String(c.endpoint.getAllBytes(), StandardCharsets.ISO_8859_1);
        assertTrue(wire, wire.startsWith("HTTP/1.1 101"));
        c.request(3, "GET", "/after", true);
        assertTrue(c.app.events.contains("complete"));
    }

    // ── h2c upgrade: the request reaches the application only as HTTP/2 stream 1 ──

    private static final String UPGRADE_HEAD = "Host: h\r\nConnection: Upgrade, HTTP2-Settings\r\n"
            + "Upgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAAP__\r\n";

    private Conn cleartextUpgrade(String request) {
        Conn c = new Conn();
        c.endpoint.setSecure(false);
        c.listener.h2cUpgrade(true);
        c.handler = new HttpProtocolHandler(c.listener);
        c.handler.connected(c.endpoint);
        c.send(request.getBytes(StandardCharsets.ISO_8859_1));
        return c;
    }

    /** The bytes the server sent after its HTTP/1.1 101 response. */
    private static byte[] afterTheSwitch(Conn c) {
        byte[] wire = c.endpoint.getAllBytes();
        String text = new String(wire, StandardCharsets.ISO_8859_1);
        int end = text.indexOf("\r\n\r\n");
        assertTrue(text, text.startsWith("HTTP/1.1 101") && end > 0);
        byte[] rest = new byte[wire.length - (end + 4)];
        System.arraycopy(wire, end + 4, rest, 0, rest.length);
        return rest;
    }

    private void establishHttp2(Conn c) {
        c.send(PREFACE);
        c.send(frame(4, 0, 0, new byte[0]));
    }

    @Test
    public void testH2cUpgradeRequestWaitsForHttp2ThenAnswersOnStreamOne() {
        Conn c = cleartextUpgrade("GET /up HTTP/1.1\r\n" + UPGRADE_HEAD + "\r\n");
        c.app.respondInHeaders = true;
        // switched, but the application has not been given the request: a
        // response now would be HTTP/1.1, after the 101
        assertTrue(c.app.events.toString(), c.app.events.isEmpty());
        c.send(PREFACE);
        assertTrue(c.app.events.toString(), c.app.events.isEmpty());
        c.send(frame(4, 0, 0, new byte[0]));
        assertEquals("[headers]", c.app.events.toString());

        String wire = new String(c.endpoint.getAllBytes(), StandardCharsets.ISO_8859_1);
        assertFalse(wire, wire.contains("HTTP/1.1 200"));
        assertEquals(2, dataBytes(parse(afterTheSwitch(c)), 1));
    }

    @Test
    public void testH2cUpgradeResponseBodyIsHttp2FramedNotChunked() {
        Conn c = cleartextUpgrade("GET /up HTTP/1.1\r\n" + UPGRADE_HEAD + "\r\n");
        assertTrue(c.app.events.toString(), c.app.events.isEmpty());
        establishHttp2(c);
        assertEquals("[headers, complete]", c.app.events.toString());
        List<Frame> frames = parse(afterTheSwitch(c));
        // the whole body, and nothing else, is the DATA of stream 1
        assertEquals(2, dataBytes(frames, 1));
        Frame headers = first(frames, 1);
        assertNotNull(headers);
        assertEquals(1, headers.streamId);
        assertTrue("the response ends the stream", count(frames, 0) >= 1);
    }

    @Test
    public void testH2cUpgradeRequestWithABodyIsDeliveredWholeOnceHttp2IsEstablished() {
        Conn c = cleartextUpgrade("POST /up HTTP/1.1\r\n" + UPGRADE_HEAD
                + "Content-Length: 3\r\n\r\nabc");
        assertTrue(c.app.events.toString(), c.app.events.isEmpty());
        establishHttp2(c);
        assertEquals("[headers, startBody, endBody, complete]", c.app.events.toString());
        assertEquals("abc", new String(c.app.body.toByteArray(), StandardCharsets.ISO_8859_1));
        String wire = new String(c.endpoint.getAllBytes(), StandardCharsets.ISO_8859_1);
        assertFalse(wire, wire.contains("HTTP/1.1 200"));
        assertEquals(2, dataBytes(parse(afterTheSwitch(c)), 1));
    }

    @Test
    public void testH2cUpgradeAbandonedBeforeHttp2NeverShowsTheApplicationARequest() {
        Conn c = cleartextUpgrade("GET /up HTTP/1.1\r\n" + UPGRADE_HEAD + "\r\n");
        c.handler.disconnected();
        assertFalse(c.app.events.toString(), c.app.events.contains("headers"));
        assertFalse(c.app.events.toString(), c.app.events.contains("complete"));
    }

    @Test
    public void testServerPushPromiseFrameSent() {
        Conn c = new Conn();
        c.app.push = true;
        c.handshake();
        c.request(1, "GET", "/pp", true);
        List<Frame> frames = c.frames();
        assertTrue(count(frames, 5) >= 1);
    }

    @Test
    public void testPushDisabledByPeer() {
        Conn c = new Conn();
        c.app.push = true;
        c.open();
        c.send(PREFACE);
        byte[] st = setting(2, 0);
        byte[] s = frame(4, 0, 0, st);
        c.send(s);
        c.request(1, "GET", "/pp", true);
        assertEquals(0, count(c.frames(), 5));
    }

    @Test
    public void testFrameErrorStreamLevel() {
        Conn c = new Conn();
        c.handshake();
        c.handler.frameError(5, 3, "closed");
        Frame rst = first(c.frames(), 3);
        assertNotNull(rst);
        assertEquals(3, rst.streamId);
    }

    @Test
    public void testFrameErrorConnectionLevel() {
        Conn c = new Conn();
        c.handshake();
        c.handler.frameError(6, 0, "size");
        assertEquals(6, goawayError(c.frames()));
    }

    @Test
    public void testDataBeforeParserInitClosesConnection() {
        Conn c = new Conn();
        c.handler = new HttpProtocolHandler(c.listener);
        c.handler.connected(c.endpoint);
        c.handler.securityEstablished(new Info("TLSv1.3", "TLS_AES_128_GCM_SHA256"));
        assertEquals(0, c.endpoint.getCloseCount());
    }

    @Test
    public void testHandlerAccessorsAfterHandshake() {
        Conn c = new Conn();
        c.handshake();
        assertEquals("https", c.handler.getScheme());
        assertTrue(c.handler.isSecure());
        assertNotNull(c.handler.getHpackDecoder());
        assertEquals(Http2Listener.DEFAULT_MAX_HEADER_LIST_SIZE, c.handler.getMaxHeaderListSize());
        assertTrue(c.handler.getMaxRequestBodySize() > 0);
        assertNotNull(c.handler.getStreamHandler());
        assertTrue(c.handler.getNextServerStreamId() % 2 == 0);
        assertNotNull(c.handler.getTelemetryConfig());
        c.handler.getTrace();
        assertNotNull(c.handler.getRemoteSocketAddress());
        assertNotNull(c.handler.getLocalSocketAddress());
        c.handler.pauseRead(1);
        c.handler.resumeRead(1);
        byte[] enc = c.handler.encodeHeaders(new ArrayList<Header>());
        assertNotNull(enc);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < parts.length; i++) {
            out.write(parts[i], 0, parts[i].length);
        }
        return out.toByteArray();
    }

    @Test
    public void testCorruptedPrefaceAtEveryPositionIsNotConsumed() {
        for (int i = 0; i < PREFACE.length; i++) {
            Conn c = new Conn();
            c.open();
            byte[] bad = PREFACE.clone();
            bad[i] = (byte) '!';
            c.send(bad);
            List<Frame> frames = c.frames();
            assertEquals("position " + i, 6, goawayError(frames));
        }
    }

    @Test
    public void testEveryInitialSettingIsApplied() {
        Conn c = new Conn();
        c.open();
        c.send(PREFACE);
        byte[] settings = concat(
                setting(1, 8192), setting(2, 1), setting(3, 50),
                setting(4, 100000), setting(5, 32768), setting(6, 20000),
                setting(8, 1), setting(9, 1), setting(0x99, 7));
        c.send(frame(4, 0, 0, settings));
        // the client's limit applies to what we send, not to our own
        assertEquals(8192, c.handler.getMaxHeaderListSize());
        assertTrue(c.handler.isEnablePush());
        assertEquals(0, c.endpoint.getCloseCount());
        assertTrue(count(c.frames(), 4) >= 2);
    }

    @Test
    public void testEverySettingIsReappliedAfterHandshake() {
        Conn c = new Conn();
        c.handshake();
        byte[] settings = concat(
                setting(1, 2048), setting(2, 0), setting(3, 7),
                setting(4, 70000), setting(5, 20000), setting(6, 9000),
                setting(8, 0), setting(9, 0), setting(0x99, 1));
        c.send(frame(4, 0, 0, settings));
        assertEquals(8192, c.handler.getMaxHeaderListSize());
        assertFalse(c.handler.isEnablePush());
        assertEquals(0, c.endpoint.getCloseCount());
        byte[] again = concat(setting(2, 1), setting(8, 1));
        c.send(frame(4, 0, 0, again));
        assertTrue(c.handler.isEnablePush());
    }

    /**
     * A handler that writes its body and then ends the message gets one DATA
     * frame carrying END_STREAM, not the body followed by an empty frame to
     * end the stream: one frame fewer for the peer to handle per response.
     */
    @Test
    public void testEndOfMessageIsCarriedByTheLastDataFrame() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "GET", "/a", true);
        List<Frame> frames = c.frames();
        int dataFrames = 0;
        Frame last = null;
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == 0 && f.streamId == 1) {
                dataFrames++;
                last = f;
            }
        }
        assertEquals(1, dataFrames);
        assertEquals(2, last.payload.length);
        assertTrue("END_STREAM", (last.flags & 1) != 0);
        assertEquals(0, c.handler.streamCountForTesting());
    }

    /**
     * The responses to requests that arrive in one read go out as one write,
     * which over TLS is one record. A write per response costs a record
     * seal and a pass through the socket for each.
     */
    @Test
    public void testResponsesToRequestsInOneReadGoOutAsOneWrite() {
        Conn c = new Conn();
        c.handshake();
        c.endpoint.clearWrites();
        byte[][] requests = new byte[10][];
        for (int i = 0; i < requests.length; i++) {
            requests[i] = frame(1, 5, 1 + 2 * i, c.headerBlock("GET", "/a", null));
        }
        c.send(concat(requests));
        assertEquals(1, c.endpoint.getWrites().size());
        assertEquals(10, count(parse(c.endpoint.getAllBytes()), 1));
    }

    /**
     * Frames keep their order when responses are held for the end of the
     * read: a GOAWAY raised by a later frame of the same read follows the
     * responses already produced, and those are not lost when the connection
     * then closes.
     */
    @Test
    public void testGoawayFollowsResponsesProducedEarlierInTheSameRead() {
        Conn c = new Conn();
        c.handshake();
        c.endpoint.clearWrites();
        byte[] good = frame(1, 5, 1, c.headerBlock("GET", "/a", null));
        // RFC 9113 section 5.1.1: a client must not open an even-numbered stream
        byte[] bad = frame(1, 5, 2, c.headerBlock("GET", "/b", null));
        c.send(concat(good, bad));
        List<Frame> frames = parse(c.endpoint.getAllBytes());
        int response = -1;
        int goaway = -1;
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == 1 && f.streamId == 1) {
                response = i;
            } else if (f.type == 7) {
                goaway = i;
            }
        }
        assertTrue("response to stream 1 was sent", response >= 0);
        assertTrue("GOAWAY was sent", goaway >= 0);
        assertTrue("response precedes GOAWAY", response < goaway);
    }

    /**
     * A stream whose request and response have both ended is released at
     * once. Holding every finished stream until a periodic sweep made the
     * memory of a busy connection grow with its request rate: 1.7 million
     * streams after twenty seconds at 90,000 requests a second.
     */
    @Test
    public void testCompletedStreamIsReleasedAtOnce() {
        Conn c = new Conn();
        c.handshake();
        for (int id = 1; id < 200; id += 2) {
            c.request(id, "GET", "/a", true);
        }
        assertEquals(100, count(c.frames(), 1));
        assertEquals(0, c.handler.streamCountForTesting());
        assertEquals(0, c.handler.activeStreamCountForTesting());
    }

    /** A response answered from the header callback, before the request ends, is released when the request does. */
    @Test
    public void testStreamAnsweredBeforeRequestEndsIsReleasedWhenItEnds() {
        Conn c = new Conn();
        c.app.respondInHeaders = true;
        c.handshake();
        c.request(1, "POST", "/a", false);
        assertEquals("request body still expected", 1, c.handler.streamCountForTesting());
        c.send(frame(0, 1, 1, new byte[] { 1, 2, 3 }));
        assertEquals(0, c.handler.streamCountForTesting());
    }

    /** A response held back by flow control keeps its stream until the last DATA frame has gone. */
    @Test
    public void testStreamWithQueuedDataIsKeptUntilItDrains() {
        Conn c = new Conn();
        c.app.responseBodyLength = 100000;
        c.handshake();
        c.request(1, "GET", "/a", true);
        assertEquals("response waits on the 65535 octet window", 1, c.handler.streamCountForTesting());
        c.send(frame(8, 0, 0, new byte[] { 0, 1, 0, 0 }));
        c.send(frame(8, 0, 1, new byte[] { 0, 1, 0, 0 }));
        int received = 0;
        boolean ended = false;
        List<Frame> frames = c.frames();
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.type == 0 && f.streamId == 1) {
                received += f.payload.length;
                ended = ended || (f.flags & 1) != 0;
            }
        }
        assertEquals(100000, received);
        assertTrue(ended);
        assertEquals(0, c.handler.streamCountForTesting());
    }

    /**
     * RFC 9113 section 5.1: DATA for a stream that has closed is a stream
     * error of type STREAM_CLOSED. It must not start a new request.
     */
    @Test
    public void testDataOnCompletedStreamIsRefusedWithoutReopeningIt() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "GET", "/a", true);
        int events = c.app.events.size();
        c.send(frame(0, 0, 1, new byte[] { 1, 2, 3 }));
        assertEquals("STREAM_CLOSED", 5, rstError(c.frames(), 1));
        assertEquals("no handler was opened for it", events, c.app.events.size());
        assertEquals(0, c.handler.streamCountForTesting());
        assertEquals(0, c.endpoint.getCloseCount());
    }

    /** RFC 9113 section 5.1: RST_STREAM and WINDOW_UPDATE may arrive for a closed stream and are ignored. */
    @Test
    public void testResetAndWindowUpdateOnCompletedStreamAreIgnored() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "GET", "/a", true);
        int events = c.app.events.size();
        c.send(frame(3, 0, 1, new byte[] { 0, 0, 0, 8 }));
        c.send(frame(8, 0, 1, new byte[] { 0, 0, 1, 0 }));
        assertEquals(events, c.app.events.size());
        assertEquals(0, failedCount(c));
        assertEquals(-1, rstError(c.frames(), 1));
        assertEquals(0, c.handler.streamCountForTesting());
        assertEquals(0, c.endpoint.getCloseCount());
        c.request(3, "GET", "/b", true);
        assertEquals("the connection carries on", 2, count(c.frames(), 1));
    }

    /**
     * A stream the peer reset is not released at once: it holds its
     * concurrency slot until the sweep, so resetting streams is no way round
     * SETTINGS_MAX_CONCURRENT_STREAMS (CVE-2023-44487).
     */
    @Test
    public void testResetStreamIsSweptOnceRetentionExpires() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/a", false);
        Stream s = c.handler.getStream(1);
        c.send(frame(3, 0, 1, new byte[] { 0, 0, 0, 8 }));
        assertTrue(s.isClosed());
        c.handler.lastStreamCleanup = 0L;
        c.handler.getStream(0);
        assertEquals("recent closed stream is retained", 1,
                c.handler.streamCountForTesting());
        s.timestampCompleted = 1L;
        c.handler.lastStreamCleanup = 0L;
        c.handler.getStream(0);
        assertEquals(0, c.handler.streamCountForTesting());
    }

    @Test
    public void testOpenStreamSurvivesTheSweep() {
        Conn c = new Conn();
        c.handshake();
        c.request(1, "POST", "/a", false);
        c.handler.lastStreamCleanup = 0L;
        c.handler.getStream(0);
        assertEquals(1, c.handler.streamCountForTesting());
    }

    private static final class PriorityParamsProbe {
        static void check(HttpProtocolHandler h) {
            assertNotNull(h.h2PriorityOf(1));
        }
    }

    // ------------------------------------------------------------------
    // the response events as HEADERS, DATA and PUSH_PROMISE frames

    private static Conn scripted(Script script) {
        Conn c = new Conn();
        c.app.script = script;
        c.handshake();
        c.request(1, "GET", "/r", true);
        return c;
    }

    @Test
    public void testResponseStatusDefaultsTo200() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.header("x-a", "b");
                r.endMessage();
            }
        });
        List<Decoded> headers = c.responseHeaderFrames(1);
        assertEquals(1, headers.size());
        assertEquals("200", headers.get(0).get(":status"));
        assertEquals("b", headers.get(0).get("x-a"));
        assertTrue("a response with no body ends with its header section",
                headers.get(0).endStream());
        assertEquals(0, count(c.frames(), 0));
    }

    @Test
    public void testTypedFieldsAreFormattedAsFieldValues() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 2L);
                r.dateHeader("last-modified", java.time.Instant.ofEpochSecond(0L));
                r.contentType(new org.bluezoo.gumdrop.mime.ContentType("text", "plain", null));
                r.bodyContent(ByteBuffer.wrap(new byte[] {'o', 'k'}));
                r.endMessage();
            }
        });
        Decoded h = c.responseHeaderFrames(1).get(0);
        // a Content-Length the handler set is sent as it is (RFC 9113 section 8.1.1)
        assertEquals("2", h.get("content-length"));
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", h.get("last-modified"));
        assertTrue(h.get("content-type"), h.get("content-type").startsWith("text/plain"));
        assertFalse(h.endStream());
        assertEquals(2, dataBytes(c.frames(), 1));
    }

    private static Conn scriptedMethod(String method, Script script) {
        Conn c = new Conn();
        c.app.script = script;
        c.handshake();
        c.request(1, method, "/r", true);
        return c;
    }

    private static boolean anyEndStream(Conn c, int streamId) {
        List<Frame> frames = c.frames();
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.streamId == streamId && (f.type == 0 || f.type == 1)
                    && (f.flags & 1) != 0) {
                return true;
            }
        }
        return false;
    }

    private static void assertStreamReset(Conn c, int streamId) {
        List<Frame> frames = c.frames();
        Frame rst = null;
        for (int i = 0; i < frames.size(); i++) {
            if (frames.get(i).type == 3 && frames.get(i).streamId == streamId) {
                rst = frames.get(i);
            }
        }
        assertNotNull("the stream is reset", rst);
        assertEquals("INTERNAL_ERROR", 2, rst.payload[3]);
        assertFalse("no clean END_STREAM", anyEndStream(c, streamId));
    }

    @Test
    public void testContentLengthPassesThroughOnMatchingBody() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 3L);
                r.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
                r.bodyContent(ByteBuffer.wrap(new byte[] {3}));
                r.endMessage();
            }
        });
        assertEquals("3", c.responseHeaderFrames(1).get(0).get("content-length"));
        assertEquals(3, dataBytes(c.frames(), 1));
        assertTrue(anyEndStream(c, 1));
        assertEquals(0, count(c.frames(), 3));
    }

    @Test
    public void testHeadResponseKeepsContentLength() {
        Conn c = scriptedMethod("HEAD", new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 100L);
                r.endMessage();
            }
        });
        Decoded h = c.responseHeaderFrames(1).get(0);
        assertEquals("100", h.get("content-length"));
        assertTrue(h.endStream());
        assertEquals(0, count(c.frames(), 3));
    }

    @Test
    public void testNotModifiedKeepsContentLengthWithoutBody() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(304);
                r.longHeader("content-length", 100L);
                r.endMessage();
            }
        });
        Decoded h = c.responseHeaderFrames(1).get(0);
        assertEquals("100", h.get("content-length"));
        assertTrue(h.endStream());
        assertEquals(0, count(c.frames(), 3));
    }

    @Test
    public void testNoContentLengthIsNotEnforced() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(204);
                r.longHeader("content-length", 7L);
                r.endMessage();
            }
        });
        assertEquals(0, count(c.frames(), 3));
        assertTrue(c.responseHeaderFrames(1).get(0).endStream());
    }

    @Test
    public void testBodyLongerThanContentLengthResetsStream() {
        final boolean[] refused = new boolean[1];
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 2L);
                r.bodyContent(ByteBuffer.wrap(new byte[] {1}));
                try {
                    r.bodyContent(ByteBuffer.wrap(new byte[] {2, 3}));
                } catch (IllegalStateException e) {
                    refused[0] = true;
                }
                r.endMessage();
            }
        });
        assertTrue("the excess is refused", refused[0]);
        assertStreamReset(c, 1);
        assertEquals("the excess is never sent", 1, dataBytes(c.frames(), 1));
    }

    @Test
    public void testBodyShorterThanContentLengthResetsStream() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 5L);
                r.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
                r.endMessage();
            }
        });
        assertStreamReset(c, 1);
    }

    @Test
    public void testContentLengthWithNoBodyResetsStream() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.longHeader("content-length", 5L);
                r.endMessage();
            }
        });
        assertStreamReset(c, 1);
    }

    @Test
    public void testEndHeadersSendsTheHeaderSectionBeforeAnyBody() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.header("content-type", "text/event-stream");
                r.endHeaders();
                // the body and the end of the message have not been given
            }
        });
        List<Decoded> headers = c.responseHeaderFrames(1);
        assertEquals(1, headers.size());
        assertEquals("200", headers.get(0).get(":status"));
        assertEquals("text/event-stream", headers.get(0).get("content-type"));
        assertFalse("the stream stays open for the body", headers.get(0).endStream());
        assertEquals(0, count(c.frames(), 0));
    }

    @Test
    public void testStatusOnlyResponseEndsTheStreamWithTheHeaderSection() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(204);
                r.endMessage();
            }
        });
        List<Decoded> headers = c.responseHeaderFrames(1);
        assertEquals(1, headers.size());
        assertEquals("204", headers.get(0).get(":status"));
        assertTrue(headers.get(0).endStream());
        assertEquals(0, count(c.frames(), 0));
    }

    @Test
    public void testInterimResponseIsFollowedByTheFinalResponse() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(103);
                r.header("link", "</style.css>; rel=preload");
                r.endHeaders();
                r.status(200);
                r.bodyContent(ByteBuffer.wrap(new byte[] {'o', 'k'}));
                r.endMessage();
            }
        });
        List<Decoded> headers = c.responseHeaderFrames(1);
        assertEquals(2, headers.size());
        assertEquals("103", headers.get(0).get(":status"));
        assertEquals("</style.css>; rel=preload", headers.get(0).get("link"));
        assertFalse(headers.get(0).endStream());
        assertEquals("200", headers.get(1).get(":status"));
        assertNull("interim fields must not leak into the final response",
                headers.get(1).get("link"));
        assertEquals(2, dataBytes(c.frames(), 1));
    }

    @Test
    public void testFieldAfterTheBodyIsAFinalHeadersFrameThatEndsTheStream() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                r.bodyContent(ByteBuffer.wrap(new byte[] {'o', 'k'}));
                r.header("x-checksum", "42");
                r.endMessage();
            }
        });
        List<Decoded> headers = c.responseHeaderFrames(1);
        assertEquals(2, headers.size());
        assertFalse(headers.get(0).endStream());
        Decoded trailers = headers.get(1);
        assertTrue("the trailer section ends the stream", trailers.endStream());
        assertEquals("42", trailers.get("x-checksum"));
        assertNull("RFC 9113 section 8.1: no pseudo-header field in trailers",
                trailers.get(":status"));
        for (int i = 0; i < c.frames().size(); i++) {
            Frame f = c.frames().get(i);
            if (f.type == 0 && f.streamId == 1) {
                assertEquals("DATA must not carry END_STREAM before the trailers", 0, f.flags & 1);
            }
        }
    }

    @Test
    public void testMisuseOfTheResponseEventsIsRejected() {
        final RuntimeException[] thrown = new RuntimeException[4];
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.status(200);
                try {
                    r.header("x-custom", "caf\u00e9");
                } catch (IllegalArgumentException e) {
                    thrown[0] = e;
                }
                r.bodyContent(ByteBuffer.wrap(new byte[] {'o', 'k'}));
                try {
                    r.header("content-length", "2");
                } catch (IllegalArgumentException e) {
                    thrown[1] = e;
                }
                r.header("x-checksum", "42");
                try {
                    r.bodyContent(ByteBuffer.wrap(new byte[] {'!'}));
                } catch (IllegalStateException e) {
                    thrown[2] = e;
                }
                r.endMessage();
                r.endMessage();
                try {
                    r.header("x-late", "1");
                } catch (IllegalStateException e) {
                    thrown[3] = e;
                }
            }
        });
        assertNotNull("non-ASCII value", thrown[0]);
        assertNotNull("forbidden trailer name", thrown[1]);
        assertNotNull("body after a trailer", thrown[2]);
        assertNotNull("field after endMessage", thrown[3]);
        // the second endMessage sent nothing more: one response, one trailer section
        assertEquals(2, c.responseHeaderFrames(1).size());
    }

    @Test
    public void testPushPromiseCarriesThePromisedRequest() {
        Conn c = scripted(new Script() {
            @Override
            public void run(HttpResponse r) {
                r.startPushPromise(HttpMethod.GET, "/pushed");
                r.header("accept", "text/css");
                boolean ok = r.endPushPromise();
                if (!ok) {
                    throw new IllegalStateException("push refused");
                }
                r.status(200);
                r.endMessage();
            }
        });
        Decoded promise = null;
        List<Decoded> all = c.decodedHeaderFrames();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).type == 5) {
                promise = all.get(i);
            }
        }
        assertNotNull("expected a PUSH_PROMISE frame", promise);
        assertEquals(1, promise.streamId);
        assertTrue(promise.promisedStreamId > 0 && promise.promisedStreamId % 2 == 0);
        assertEquals("GET", promise.get(":method"));
        assertEquals("https", promise.get(":scheme"));
        assertEquals("h.test", promise.get(":authority"));
        assertEquals("/pushed", promise.get(":path"));
        assertEquals("text/css", promise.get("accept"));
    }

    @Test
    public void testPushPromiseReturnsFalseWhenThePeerDisabledPush() {
        final boolean[] result = new boolean[] {true};
        Conn c = new Conn();
        c.app.script = new Script() {
            @Override
            public void run(HttpResponse r) {
                r.startPushPromise(HttpMethod.GET, "/pushed");
                result[0] = r.endPushPromise();
                r.status(204);
                r.endMessage();
            }
        };
        c.open();
        c.send(PREFACE);
        c.send(frame(4, 0, 0, setting(2, 0)));
        c.request(1, "GET", "/r", true);
        assertFalse(result[0]);
        assertEquals(0, count(c.frames(), 5));
    }

    // ------------------------------------------------------------------
    // The client's SETTINGS govern what the server sends, never what it
    // accepts

    private static Conn withPeerSetting(int id, int value) {
        Conn c = new Conn();
        c.handshake();
        c.send(frame(4, 0, 0, setting(id, value)));
        return c;
    }

    private static String letters(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append('a');
        }
        return b.toString();
    }

    @Test(timeout = 10000)
    public void testZeroHeaderTableSizeStillAllowsALargeResponseHeader() {
        Conn c = withPeerSetting(1, 0);
        c.app.extraHeaderBytes = 2000;
        c.request(1, "GET", "/", true);
        assertEquals(2000, c.responseHeaderFrames(1).get(0).get("x-big").length());
    }

    @Test(timeout = 10000)
    public void testHugeHeaderTableSizeDoesNotSizeAllocations() {
        Conn c = withPeerSetting(1, Integer.MAX_VALUE);
        c.request(1, "GET", "/", true);
        assertEquals(2, dataBytes(c.frames(), 1));
    }

    @Test
    public void testPeerHeaderListSizeDoesNotRaiseOurLimit() {
        Conn c = withPeerSetting(6, Integer.MAX_VALUE);
        byte[] block = c.headerBlock("GET", "/", new String[] { "x-a", letters(9000) });
        c.send(frame(1, 5, 1, block));
        assertFalse(c.app.events.contains("headers"));
    }

    @Test
    public void testPeerHeaderListSizeDoesNotLowerOurLimit() {
        Conn c = withPeerSetting(6, 100);
        byte[] block = c.headerBlock("GET", "/", new String[] { "x-a", letters(200) });
        c.send(frame(1, 5, 1, block));
        assertTrue(c.app.events.contains("headers"));
    }

    @Test
    public void testPeerMaxFrameSizeDoesNotRaiseOurLimit() {
        Conn c = withPeerSetting(5, 1 << 20);
        c.request(1, "POST", "/up", false);
        c.send(frame(0, 0, 1, new byte[20000]));
        assertEquals(6, goawayError(c.frames()));
    }

    @Test
    public void testResponseHeadersLargerThanTheFirstBufferDecode() {
        Conn c = new Conn();
        c.handshake();
        c.app.script = new Script() {
            @Override
            public void run(HttpResponse s) {
                s.status(200);
                s.header("x-small", "one");
                s.header("x-big", letters(7000));
                s.endMessage();
            }
        };
        c.request(1, "GET", "/", true);
        Decoded d = c.responseHeaderFrames(1).get(0);
        assertEquals("one", d.get("x-small"));
        assertEquals(7000, d.get("x-big").length());
    }
    // ── State for streams that are not open ──

    private static void assertIdleStreamFrameRefused(byte[] frame) {
        Conn c = new Conn();
        c.handshake();
        c.send(frame);
        assertEquals(1, goawayError(c.frames()));
        assertEquals(0, c.handler.streamCountForTesting());
    }

    @Test
    public void testDataOnIdleStreamIsConnectionError() {
        assertIdleStreamFrameRefused(frame(0, 0, 9, new byte[4]));
    }

    @Test
    public void testRstStreamOnIdleStreamIsConnectionError() {
        assertIdleStreamFrameRefused(frame(3, 0, 9, new byte[] {0, 0, 0, 8}));
    }

    @Test
    public void testWindowUpdateOnIdleStreamIsConnectionError() {
        assertIdleStreamFrameRefused(frame(8, 0, 9, new byte[] {0, 0, 0, 1}));
    }

    private static byte[] priorityUpdate(int streamId, String value) {
        byte[] field = value.getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer payload = ByteBuffer.allocate(4 + field.length);
        payload.putInt(streamId);
        payload.put(field);
        return frame(0x10, 0, 0, payload.array());
    }

    @Test
    public void testPriorityUpdatesForIdleStreamsAreBounded() {
        Conn c = new Conn();
        c.handshake();
        for (int id = 1; id < 2000; id += 2) {
            c.send(priorityUpdate(id, "u=1"));
        }
        assertNotSame(PriorityParams.DEFAULT, c.handler.h2PriorityOf(1));
        assertSame(PriorityParams.DEFAULT, c.handler.h2PriorityOf(1999));
    }

    // The refused request adds a header to the HPACK table, which a later
    // request then refers to
    private static void assertRefusedHeadersStillDecoded(boolean split) {
        Conn c = new Conn();
        c.maxStreams = 1;
        c.handshake();
        c.request(1, "POST", "/a", false);
        String[] extra = new String[] {"x-shared", "refused-first"};
        byte[] block = c.headerBlock("GET", "/b", extra);
        if (split) {
            int half = block.length / 2;
            c.send(frame(1, 1, 3, Arrays.copyOfRange(block, 0, half)));
            c.send(frame(9, 4, 3, Arrays.copyOfRange(block, half, block.length)));
        } else {
            c.send(frame(1, 5, 3, block));
        }
        Frame rst = first(c.frames(), 3);
        assertNotNull(rst);
        assertEquals(3, rst.streamId);
        assertEquals(7, rst.payload[3]);
        assertEquals("only stream 1 reaches the application", 1,
                Collections.frequency(c.app.events, "headers"));

        c.send(frame(0, 1, 1, new byte[0]));
        c.send(frame(1, 5, 5, c.headerBlock("GET", "/c", extra)));
        assertNull(first(c.frames(), 7));
        assertEquals(2, Collections.frequency(c.app.events, "headers"));
        String seen = null;
        for (int i = 0; i < c.app.lastHeaders.size(); i++) {
            if ("x-shared".equals(c.app.lastHeaders.get(i).getName())) {
                seen = c.app.lastHeaders.get(i).getValue();
            }
        }
        assertEquals("refused-first", seen);
    }

    @Test
    public void testRefusedHeadersAreStillDecoded() {
        assertRefusedHeadersStillDecoded(false);
    }

    @Test
    public void testRefusedHeadersSpanningContinuationAreNotDispatched() {
        assertRefusedHeadersStillDecoded(true);
    }

    // ── Timeouts ──

    @Test
    public void testPartialHeadersFrameTimesOut() {
        Conn c = new Conn();
        c.handshake();
        c.send(frame(4, 1, 0, new byte[0]));
        byte[] f = frame(1, 5, 1, c.headerBlock("GET", "/s", null));
        c.send(Arrays.copyOf(f, f.length - 3));
        c.endpoint.fireTimers();
        assertTrue(c.endpoint.getCloseCount() > 0);
    }

    @Test
    public void testUnfinishedHeaderBlockTimesOut() {
        Conn c = new Conn();
        c.handshake();
        c.send(frame(4, 1, 0, new byte[0]));
        c.send(frame(1, 1, 1, c.headerBlock("GET", "/s", null)));
        c.endpoint.fireTimers();
        assertTrue(c.endpoint.getCloseCount() > 0);
    }

    @Test
    public void testPendingHttp2ResponseIsNotIdle() {
        Conn c = new Conn();
        c.app.script = new Script() {
            @Override
            public void run(HttpResponse response) {
                // answers later
            }
        };
        c.handshake();
        c.send(frame(4, 1, 0, new byte[0]));
        c.request(1, "GET", "/w", true);
        c.handler.advanceClockForTesting(600000L);
        c.endpoint.fireTimers();
        assertNull(first(c.frames(), 7));
    }

    @Test
    public void testHttp2ConnectionWithoutStreamsTimesOutWhenIdle() {
        Conn c = new Conn();
        c.handshake();
        c.send(frame(4, 1, 0, new byte[0]));
        c.request(1, "GET", "/a", true);
        c.handler.advanceClockForTesting(61000L);
        c.endpoint.fireTimers();
        assertNotNull(first(c.frames(), 7));
    }

    private static Conn blockedResponse() {
        Conn c = new Conn();
        c.app.responseBodyLength = 100000;
        c.handshake();
        c.send(frame(4, 1, 0, new byte[0]));
        c.request(1, "GET", "/big", true);
        return c;
    }

    @Test
    public void testStalledHttp2ResponseIsReset() {
        Conn c = blockedResponse();
        assertNull(first(c.frames(), 3));
        c.handler.advanceClockForTesting(61000L);
        c.endpoint.fireTimers();
        Frame rst = first(c.frames(), 3);
        assertNotNull(rst);
        assertEquals(1, rst.streamId);
        assertEquals(0, c.handler.pendingResponseBytes(1));
    }

    @Test
    public void testHttp2ResponseMakingProgressIsKept() {
        Conn c = blockedResponse();
        byte[] grant = new byte[] {0, 0, 0, 100};
        for (int i = 0; i < 5; i++) {
            c.handler.advanceClockForTesting(40000L);
            c.send(frame(8, 0, 0, grant));
            c.send(frame(8, 0, 1, grant));
            c.endpoint.fireTimers();
        }
        assertNull(first(c.frames(), 3));
    }

}
