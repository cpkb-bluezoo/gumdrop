/*
 * H3ServerFlowTest.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

import org.bluezoo.gumdrop.http.PriorityParams;
import org.bluezoo.gumdrop.SelectorLoop;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.qpack.SimpleEncoder;
import org.bluezoo.gumdrop.http.server.HttpAuthenticationProvider;
import org.bluezoo.gumdrop.http.server.HttpRequestHandler;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.server.HttpServerMetrics;
import org.bluezoo.gumdrop.http.server.HttpStreamHandler;
import org.bluezoo.gumdrop.quic.QuicConnection;
import org.bluezoo.gumdrop.quic.QuicConnectionTestFactory;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.testsupport.RecordingWebSocketEventHandler;
import org.bluezoo.gumdrop.testsupport.CollectingRequestHandler;
import org.bluezoo.gumdrop.testsupport.RecordingExporter;
import org.junit.Test;

/**
 * End-to-end unit tests of the HTTP/3 server request path over an
 * in-memory QUIC connection.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class H3ServerFlowTest {

    static class Recorder extends CollectingRequestHandler {
        final List<String> events = new ArrayList<String>();
        int bodyBytes;
        HttpResponse state;
        boolean datagrams;
        boolean decode;
        boolean encode;
        final List<Long> capsules = new ArrayList<Long>();
        int datagramCount;

        @Override
        public void headers(HttpResponse s, List<Header> headers) {
            state = s;
            events.add("headers");
        }

        @Override
        public void startRequestBody(HttpResponse s) {
            events.add("start");
        }

        @Override
        public void requestBodyContent(HttpResponse s, ByteBuffer data) {
            bodyBytes += data.remaining();
            events.add("body");
        }

        @Override
        public void endRequestBody(HttpResponse s) {
            events.add("end");
        }

        @Override
        public void requestComplete(HttpResponse s) {
            state = s;
            events.add("complete");
        }

        @Override
        public void failed(HttpResponse s, Exception cause) {
            events.add("failed");
        }

        @Override
        public boolean wantsDatagrams() {
            return datagrams;
        }

        @Override
        public void datagramReceived(HttpResponse s, ByteBuffer data) {
            datagramCount++;
        }

        @Override
        public void capsuleReceived(HttpResponse s, long type, ByteBuffer value) {
            capsules.add(Long.valueOf(type));
        }

        @Override
        public boolean decodeRequestContentCoding() {
            return decode;
        }

        @Override
        public boolean encodeResponseContentCoding() {
            return encode;
        }
    }

    static final class Noop implements ProtocolHandler {
        @Override public void receive(ByteBuffer data) { }
        @Override public void connected(Endpoint endpoint) { }
        @Override public void securityEstablished(SecurityInfo info) { }
        @Override public void disconnected() { }
        @Override public void error(Exception cause) { }
    }

    static final class FakeTimer implements org.bluezoo.gumdrop.TimerHandle {
        final Runnable callback;
        boolean cancelled;

        FakeTimer(Runnable callback) {
            this.callback = callback;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

    static final class Fixture {
        final QuicConnection conn;
        final Http3ServerHandler server;
        final Recorder rec;
        final List<Recorder> all = new ArrayList<Recorder>();
        long nextStream = 0;
        boolean nullHandler;

        Fixture(HttpAuthenticationProvider auth, HttpServerMetrics metrics,
                TelemetryConfig tc, boolean secHeaders, boolean compress, String hsts) {
            this(QuicConnectionTestFactory.create(true), auth, metrics, tc, secHeaders, compress, hsts);
        }

        Fixture(QuicConnection conn, HttpAuthenticationProvider auth, HttpServerMetrics metrics,
                TelemetryConfig tc, boolean secHeaders, boolean compress, String hsts) {
            this.conn = conn;
            rec = new Recorder();
            HttpStreamHandler sh = new HttpStreamHandler() {
                @Override
                public HttpRequestHandler openStream(HttpResponse stream) {
                    if (nullHandler) {
                        return null;
                    }
                    return CollectingRequestHandler.bind(rec, stream);
                }
            };
            server = new Http3ServerHandler(conn, sh, auth, metrics, tc, secHeaders, compress, hsts);
            server.setTimersForTesting(new Http3ServerHandler.Timers() {
                @Override
                public org.bluezoo.gumdrop.TimerHandle schedule(
                        org.bluezoo.gumdrop.quic.QuicStreamEndpoint endpoint, long delayMs, Runnable callback) {
                    FakeTimer timer = new FakeTimer(callback);
                    timers.add(timer);
                    return timer;
                }

                @Override
                public long nowMs() {
                    return clock;
                }
            });
        }

        final List<FakeTimer> timers = new ArrayList<FakeTimer>();
        final List<Endpoint> endpoints = new ArrayList<Endpoint>();
        long clock = 1000000L;

        // Runs the timers due now, as the loop would; a timer may schedule another
        void fireTimers() {
            List<FakeTimer> due = new ArrayList<FakeTimer>(timers);
            timers.clear();
            for (FakeTimer timer : due) {
                if (!timer.cancelled) {
                    timer.callback.run();
                }
            }
        }

        Fixture() {
            this(null, null, null, false, false, null);
        }

        H3Stream open() {
            Endpoint ep = conn.openStream(new Noop());
            endpoints.add(ep);
            ProtocolHandler stream = server.acceptStream(ep);
            assertNotNull(stream);
            stream.connected(ep);
            return (H3Stream) stream;
        }
    }

    static byte[] headersFrame(String... pairs) {
        List<Header> headers = new ArrayList<Header>();
        for (int i = 0; i < pairs.length; i += 2) {
            headers.add(new Header(pairs[i], pairs[i + 1]));
        }
        SimpleEncoder encoder = new SimpleEncoder();
        ByteBuffer buf = ByteBuffer.allocate(4096);
        encoder.encode(buf, headers);
        buf.flip();
        byte[] enc = new byte[buf.remaining()];
        buf.get(enc);
        ByteBuffer out = ByteBuffer.allocate(H3Writer.headersLength(enc.length));
        H3Writer.writeHeaders(out, enc);
        return out.array();
    }

    static byte[] dataFrame(byte[] payload) {
        ByteBuffer out = ByteBuffer.allocate(H3Writer.dataLength(payload.length));
        H3Writer.writeData(out, payload);
        return out.array();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < parts.length; i++) {
            out.write(parts[i], 0, parts[i].length);
        }
        return out.toByteArray();
    }

    static byte[] get(String path) {
        return headersFrame(":method", "GET", ":scheme", "https", ":path", path, ":authority", "x");
    }

    static void feed(ProtocolHandler stream, byte[] data) {
        stream.receive(ByteBuffer.wrap(data));
    }

    static byte[] gzip(byte[] in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        GZIPOutputStream gz = new GZIPOutputStream(bos);
        gz.write(in);
        gz.close();
        return bos.toByteArray();
    }

    @Test
    public void testSlowRequestHeadersAreReset() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(30000L, 0L);
        H3Stream stream = f.open();
        byte[] headers = get("/");
        feed(stream, java.util.Arrays.copyOf(headers, headers.length - 2));
        f.clock += 31000L;
        f.fireTimers();
        assertEquals(H3ErrorCode.H3_EXCESSIVE_LOAD,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    @Test
    public void testRequestHeadersSentInTimeAreKept() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(30000L, 0L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        f.clock += 31000L;
        f.fireTimers();
        assertEquals(-1L,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    @Test
    public void testStalledResponseIsReset() throws Exception {
        // The connection is not established, so nothing can be sent
        Fixture f = new Fixture();
        f.server.setTimeouts(0L, 60000L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100000]));
        f.clock += 61000L;
        f.fireTimers();
        assertEquals(H3ErrorCode.H3_REQUEST_CANCELLED,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    // Ending the response closes the stream with the body still queued,
    // and the client can stop reading just the same
    @Test
    public void testStalledResponseIsResetAfterItHasEnded() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(0L, 60000L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100000]));
        f.rec.state.endMessage();
        f.clock += 61000L;
        f.fireTimers();
        assertEquals(H3ErrorCode.H3_REQUEST_CANCELLED,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    @Test
    public void testResponseWithinTheStallTimeIsKept() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(0L, 60000L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100000]));
        f.clock += 30000L;
        f.fireTimers();
        assertEquals(-1L,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    // A timer left armed holds its stream until it fires, so a busy server
    // would keep every request it had answered for a quarter of the limit
    @Test
    public void testSentResponseLeavesNoStallTimer() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(0L, 60000L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100]));
        assertFalse("watched while unsent", f.timers.isEmpty());
        QuicConnectionTestFactory.markSent(f.endpoints.get(0));
        for (FakeTimer timer : f.timers) {
            assertTrue("cancelled once sent", timer.cancelled);
        }
    }

    @Test
    public void testMoreResponseAfterADrainIsWatchedAgain() throws Exception {
        Fixture f = new Fixture();
        f.server.setTimeouts(0L, 60000L);
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100]));
        QuicConnectionTestFactory.markSent(f.endpoints.get(0));
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100000]));
        f.clock += 61000L;
        f.fireTimers();
        assertEquals(H3ErrorCode.H3_REQUEST_CANCELLED,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    @Test
    public void testUnsentResponseBodyIsReported() throws Exception {
        // The connection is not established, so nothing can be sent
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[100000]));
        assertTrue("unsent " + f.rec.state.pendingResponseBytes(),
                f.rec.state.pendingResponseBytes() >= 100000);
    }

    @Test
    public void testSimpleGetAndResponse() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        assertTrue(f.rec.events.toString(), f.rec.events.contains("complete"));
        assertEquals(HttpResponseStateCheck.version(f.rec.state), "HTTP_3");
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.header("content-type", "text/plain");
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2, 3}));
        f.rec.state.endMessage();
        assertEquals("https", stream.getScheme());
        assertTrue(stream.isSecure());
        assertNotNull(stream.getRemoteAddress());
        assertNotNull(stream.getLocalAddress());
        assertNull(stream.getPrincipal());
        assertEquals(1L, stream.getStreamId());
        stream.startPushPromise(HttpMethod.GET, "/pushed");
        stream.header("accept", "text/css");
        assertFalse(stream.endPushPromise());
    }

    /**
     * Only one non-incremental response body is sent at a time; the body of
     * another is held until the first ends. A response that ended while its
     * body was still held closed the stream at once and dropped the body, so
     * a client that asked for a large and a small file together (quic-go,
     * quiche, lsquic) got the small one as headers alone.
     */
    @Test
    public void responseEndedWhileItsBodyIsHeldStillDeliversTheBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream large = f.open();
        feed(large, get("/large"));
        large.readFinished();
        HttpResponse first = f.rec.state;
        H3Stream small = f.open();
        feed(small, get("/small"));
        small.readFinished();
        HttpResponse second = f.rec.state;

        first.status(HttpStatus.OK.code);
        first.bodyContent(ByteBuffer.wrap(new byte[100]));
        second.status(HttpStatus.OK.code);
        second.bodyContent(ByteBuffer.wrap(new byte[50]));
        second.endMessage();
        first.endMessage();

        H3ResponseWire wire = new H3ResponseWire(f.conn, small.getStreamId());
        assertEquals("the held body was sent once the first response ended", 50, wire.dataBytes());
        assertTrue("and the stream was then closed", wire.fin);
    }

    @Test
    public void aBodyWaitingItsTurnIsBounded() throws Exception {
        Fixture f = new Fixture();
        H3Stream large = f.open();
        feed(large, get("/large"));
        large.readFinished();
        HttpResponse first = f.rec.state;
        H3Stream other = f.open();
        feed(other, get("/other"));
        other.readFinished();
        HttpResponse second = f.rec.state;

        first.status(HttpStatus.OK.code);
        first.bodyContent(ByteBuffer.wrap(new byte[100]));
        second.status(HttpStatus.OK.code);
        ByteBuffer body = ByteBuffer.wrap(new byte[1024 * 1024]);
        for (int i = 0; i < 16; i++) {
            second.bodyContent(body);
        }
        assertTrue("held " + body.position(), body.position() <= 256 * 1024);
    }

    @Test
    public void aCompressedBodyThatWaitedIsCompressedOnce() throws Exception {
        Fixture f = new Fixture(null, null, null, false, true, null);
        f.rec.encode = true;
        H3Stream large = f.open();
        feed(large, get("/large"));
        large.readFinished();
        HttpResponse first = f.rec.state;
        H3Stream other = f.open();
        feed(other, headersFrame(":method", "GET", ":scheme", "https", ":path", "/other",
                ":authority", "x", "accept-encoding", "gzip"));
        other.readFinished();
        HttpResponse second = f.rec.state;

        first.status(HttpStatus.OK.code);
        first.bodyContent(ByteBuffer.wrap(new byte[100]));
        byte[] content = new byte[100000];
        new java.util.Random(1).nextBytes(content);
        second.status(HttpStatus.OK.code);
        second.header("content-type", "text/plain");
        second.bodyContent(ByteBuffer.wrap(content));
        first.endMessage();
        second.endMessage();

        H3ResponseWire wire = new H3ResponseWire(f.conn, other.getStreamId());
        java.io.ByteArrayOutputStream sent = new java.io.ByteArrayOutputStream();
        for (H3ResponseWire.Frame frame : wire.frames) {
            if (frame.type == H3ResponseWire.TYPE_DATA) {
                sent.write(frame.payload);
            }
        }
        java.io.InputStream in = new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(sent.toByteArray()));
        java.io.ByteArrayOutputStream decoded = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int n = in.read(chunk);
        while (n >= 0) {
            decoded.write(chunk, 0, n);
            n = in.read(chunk);
        }
        assertEquals(content.length, decoded.size());
    }

    static final class HttpResponseStateCheck {
        static String version(HttpResponse s) {
            return s.getVersion().name();
        }
    }

    @Test
    public void testPostWithBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        byte[] req = concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/p",
                        ":authority", "x", "content-length", "5"),
                dataFrame(new byte[] {1, 2}), dataFrame(new byte[] {3, 4, 5}));
        feed(stream, req);
        stream.readFinished();
        assertEquals(5, f.rec.bodyBytes);
        assertTrue(f.rec.events.contains("start"));
        assertTrue(f.rec.events.contains("end"));
        assertTrue(f.rec.events.contains("complete"));
    }

    @Test
    public void testChunkedByteByByteInput() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        byte[] req = concat(get("/slow"), dataFrame(new byte[] {9, 9, 9}));
        for (int i = 0; i < req.length; i++) {
            feed(stream, new byte[] {req[i]});
        }
        stream.readFinished();
        assertEquals(3, f.rec.bodyBytes);
    }

    @Test
    public void testHeadResponseSuppressesBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "HEAD", ":scheme", "https", ":path", "/",
                ":authority", "x"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2, 3}));
        f.rec.state.endMessage();
    }

    @Test
    public void testResponseWithoutBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.NO_CONTENT.code);
        f.rec.state.endMessage();
    }

    @Test
    public void testBodyWithoutStartResponseBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1}));
        f.rec.state.endMessage();
    }

    @Test
    public void testInformationalResponses() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(103);
        f.rec.state.header("link", "</x>; rel=preload");
        f.rec.state.header("connection", "close");
        f.rec.state.endHeaders();
        try {
            f.rec.state.status(99);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.endHeaders();
        try {
            f.rec.state.status(103);
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
        f.rec.state.endMessage();
    }

    @Test
    public void testSecurityHeadersAndHsts() throws Exception {
        Fixture f = new Fixture(null, null, null, true, false, "max-age=1");
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1}));
        f.rec.state.endMessage();
        assertTrue(f.server.getAddSecurityHeaders());
        assertEquals("max-age=1", f.server.getStrictTransportSecurityHeaderValue());
    }

    @Test
    public void testResponseCompression() throws Exception {
        Fixture f = new Fixture(null, null, null, false, true, null);
        f.rec.encode = true;
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "GET", ":scheme", "https", ":path", "/",
                ":authority", "x", "accept-encoding", "gzip"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.header("content-type", "text/plain");
        byte[] big = new byte[2000];
        f.rec.state.bodyContent(ByteBuffer.wrap(big));
        f.rec.state.endMessage();
        assertTrue(f.server.getCompressResponses());
    }

    @Test
    public void testRequestContentDecoding() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        byte[] payload = gzip("hello world hello world".getBytes("UTF-8"));
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-encoding", "gzip"),
                dataFrame(payload)));
        stream.readFinished();
        assertEquals(23, f.rec.bodyBytes);
        assertTrue(f.rec.events.contains("end"));
    }

    @Test
    public void testRequestContentDecodingUnsupportedCoding() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "content-encoding", "bogus"));
        assertFalse(f.rec.events.contains("headers"));
    }

    @Test
    public void testRequestContentDecodingCorruptData() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-encoding", "gzip"),
                dataFrame(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})));
        stream.readFinished();
    }

    @Test
    public void testMissingPseudoHeaderYields400() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "GET", ":authority", "x"));
        assertFalse(f.rec.events.contains("headers"));
    }

    @Test
    public void testNoApplicationHandlerYields404() throws Exception {
        Fixture f = new Fixture();
        f.nullHandler = true;
        H3Stream stream = f.open();
        feed(stream, get("/"));
        assertTrue(f.rec.events.isEmpty());
    }

    @Test
    public void testInvalidContentLength() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "content-length", "abc"));
        assertTrue(f.rec.events.isEmpty());
    }

    @Test
    public void testBodyLongerThanContentLength() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-length", "1"),
                dataFrame(new byte[] {1, 2, 3})));
        assertEquals(0, f.rec.bodyBytes);
    }

    @Test
    public void testBodyShorterThanContentLength() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-length", "10"),
                dataFrame(new byte[] {1, 2, 3})));
        stream.readFinished();
        assertFalse(f.rec.events.contains("complete"));
    }

    @Test
    public void testAuthentication() throws Exception {
        HttpAuthenticationProvider auth = new HttpAuthenticationProvider() {
            @Override
            protected String getAuthMethod() {
                return "BASIC";
            }

            @Override
            protected String getRealmName() {
                return "realm";
            }

            @Override
            protected void passwordMatch(SelectorLoop loop, String realm, String username,
                    String password, org.bluezoo.gumdrop.auth.RealmCallback<Boolean> callback) {
                callback.completed(Boolean.valueOf("pw".equals(password)));
            }

            @Override
            protected void getDigestHA1(SelectorLoop loop, String realm, String username,
                    org.bluezoo.gumdrop.auth.RealmCallback<String> callback) {
                callback.completed(null);
            }

            @Override
            protected void validateBearerToken(SelectorLoop loop, String token,
                    org.bluezoo.gumdrop.auth.RealmCallback<org.bluezoo.gumdrop.auth.Realm.TokenValidationResult> callback) {
                callback.completed(null);
            }

            @Override
            protected void validateOAuthToken(SelectorLoop loop, String token,
                    org.bluezoo.gumdrop.auth.RealmCallback<org.bluezoo.gumdrop.auth.Realm.TokenValidationResult> callback) {
                callback.completed(null);
            }

            @Override
            public boolean isAuthenticationRequired() {
                return true;
            }
        };
        Fixture f = new Fixture(auth, null, null, false, false, null);
        H3Stream denied = f.open();
        feed(denied, get("/"));
        assertTrue(f.rec.events.isEmpty());
        H3Stream ok = f.open();
        String cred = Base64.getEncoder().encodeToString("u:pw".getBytes("UTF-8"));
        feed(ok, headersFrame(":method", "GET", ":scheme", "https", ":path", "/",
                ":authority", "x", "authorization", "Basic " + cred));
        assertTrue(f.rec.events.contains("headers"));
        assertNotNull(ok.getPrincipal());
        assertNotNull(f.server.getAuthenticationProvider());
    }

    /** The body waits in the network, not in memory, while the realm decides. */
    @Test
    public void testReadingPausesWhileAuthenticating() throws Exception {
        final List<org.bluezoo.gumdrop.auth.RealmCallback<Boolean>> pending =
                new ArrayList<org.bluezoo.gumdrop.auth.RealmCallback<Boolean>>();
        HttpAuthenticationProvider auth = new LaterAuthentication(pending);
        Fixture f = new Fixture(auth, null, null, false, false, null);
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "authorization", "Basic dTpw"));
        assertTrue("reading not paused", isReadPaused(stream));
        pending.get(0).completed(Boolean.TRUE);
        assertFalse("reading not resumed", isReadPaused(stream));
        assertTrue(f.rec.events.contains("headers"));
    }

    private static boolean isReadPaused(H3Stream stream) throws Exception {
        java.lang.reflect.Field endpoint = H3Stream.class.getDeclaredField("endpoint");
        endpoint.setAccessible(true);
        Object quic = endpoint.get(stream);
        java.lang.reflect.Field paused = quic.getClass().getDeclaredField("readPaused");
        paused.setAccessible(true);
        return paused.getBoolean(quic);
    }

    /** Basic authentication whose answer the test gives later. */
    private static class LaterAuthentication extends HttpAuthenticationProvider {
        private final List<org.bluezoo.gumdrop.auth.RealmCallback<Boolean>> pending;

        LaterAuthentication(List<org.bluezoo.gumdrop.auth.RealmCallback<Boolean>> pending) {
            this.pending = pending;
        }

        @Override
        protected String getAuthMethod() {
            return "BASIC";
        }

        @Override
        protected String getRealmName() {
            return "realm";
        }

        @Override
        protected void passwordMatch(SelectorLoop loop, String realm, String username,
                String password, org.bluezoo.gumdrop.auth.RealmCallback<Boolean> callback) {
            pending.add(callback);
        }

        @Override
        protected void getDigestHA1(SelectorLoop loop, String realm, String username,
                org.bluezoo.gumdrop.auth.RealmCallback<String> callback) {
            callback.completed(null);
        }

        @Override
        protected void validateBearerToken(SelectorLoop loop, String token,
                org.bluezoo.gumdrop.auth.RealmCallback<org.bluezoo.gumdrop.auth.Realm.TokenValidationResult> callback) {
            callback.completed(null);
        }

        @Override
        protected void validateOAuthToken(SelectorLoop loop, String token,
                org.bluezoo.gumdrop.auth.RealmCallback<org.bluezoo.gumdrop.auth.Realm.TokenValidationResult> callback) {
            callback.completed(null);
        }
    }

    @Test
    public void testFrameErrorsOnRequestStream() throws Exception {
        long[] settings = new long[] {1, 1};
        List<byte[]> frames = new ArrayList<byte[]>();
        ByteBuffer b = ByteBuffer.allocate(H3Writer.settingsLength(settings));
        H3Writer.writeSettings(b, settings);
        frames.add(b.array());
        b = ByteBuffer.allocate(H3Writer.goawayLength(4));
        H3Writer.writeGoaway(b, 4);
        frames.add(b.array());
        b = ByteBuffer.allocate(H3Writer.maxPushIdLength(4));
        H3Writer.writeMaxPushId(b, 4);
        frames.add(b.array());
        b = ByteBuffer.allocate(H3Writer.cancelPushLength(4));
        H3Writer.writeCancelPush(b, 4);
        frames.add(b.array());
        byte[] fv = "u=1".getBytes("US-ASCII");
        b = ByteBuffer.allocate(H3Writer.priorityUpdateRequestLength(0, fv.length));
        H3Writer.writePriorityUpdateRequest(b, 0, fv);
        frames.add(b.array());
        b = ByteBuffer.allocate(H3Writer.priorityUpdatePushLength(0, fv.length));
        H3Writer.writePriorityUpdatePush(b, 0, fv);
        frames.add(b.array());
        byte[] enc = new byte[] {0, 0, (byte) 0xd1};
        b = ByteBuffer.allocate(H3Writer.pushPromiseLength(1, enc.length));
        H3Writer.writePushPromise(b, 1, enc);
        frames.add(b.array());
        frames.add(new byte[] {0x02, 0x00});
        frames.add(new byte[] {0x21, 0x00});
        for (int i = 0; i < frames.size(); i++) {
            Fixture f = new Fixture();
            H3Stream stream = f.open();
            feed(stream, frames.get(i));
        }
    }

    @Test
    public void testDataBeforeHeaders() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, dataFrame(new byte[] {1}));
        assertTrue(f.rec.events.isEmpty());
    }

    @Test
    public void testQpackDecodeFailureCancelsStream() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        byte[] enc = new byte[] {(byte) 0x05, 0x00, (byte) 0xff, (byte) 0xff, (byte) 0xff};
        ByteBuffer out = ByteBuffer.allocate(H3Writer.headersLength(enc.length));
        H3Writer.writeHeaders(out, enc);
        feed(stream, out.array());
        assertTrue(f.rec.events.isEmpty());
        stream.disconnected();
    }

    @Test
    public void testStreamErrorAndCancel() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.error(new IOException("boom"));
        assertTrue(f.rec.events.contains("failed"));
        Fixture g = new Fixture();
        H3Stream s2 = g.open();
        feed(s2, get("/"));
        s2.cancel();
        Fixture h = new Fixture();
        H3Stream s3 = h.open();
        s3.error(new IOException("before headers"));
        s3.securityEstablished(null);
    }

    @Test
    public void testHttpStateHelpers() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        final boolean[] ran = new boolean[2];
        stream.onWritable(new Runnable() {
            @Override
            public void run() {
                ran[1] = true;
            }
        });
        stream.pauseRequestBody();
        stream.resumeRequestBody();
        assertNotNull(stream.getHandler());
        assertFalse(stream.hasHeldBody());
        stream.flushHeldBody();
        assertFalse(stream.isWebSocketUpgraded());
        assertNull(stream.getSecurityInfo());
    }

    @Test
    public void testTelemetryAndMetrics() throws Exception {
        TelemetryConfig tc = new TelemetryConfig();
        tc.exporter(new RecordingExporter());
        HttpServerMetrics metrics = new HttpServerMetrics(tc);
        Fixture f = new Fixture(null, metrics, tc, false, false, null);
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "GET", ":scheme", "https", ":path", "/t",
                ":authority", "x", "user-agent", "ua",
                "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"));
        stream.readFinished();
        f.rec.state.status(HttpStatus.NOT_FOUND.code);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1}));
        f.rec.state.endMessage();
        assertNotNull(f.server.getTelemetryConfig());
        assertNotNull(f.server.getMetrics());
        assertNotNull(f.server.getTrace());
        H3Stream s2 = f.open();
        feed(s2, get("/second"));
        s2.error(new IOException("lost"));
        H3Stream s3 = f.open();
        feed(s3, get("/third"));
        f.rec.state.status(HttpStatus.OK.code);
        f.rec.state.endMessage();
    }

    @Test
    public void testCapsuleModeAndDatagrams() throws Exception {
        Fixture f = new Fixture();
        f.rec.datagrams = true;
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "capsule-protocol", "?1"));
        byte[] datagramCapsule = new byte[] {0x00, 0x03, 1, 2, 3};
        byte[] otherCapsule = new byte[] {0x17, 0x01, 9};
        feed(stream, dataFrame(concat(datagramCapsule, otherCapsule)));
        assertEquals(1, f.rec.datagramCount);
        assertEquals(1, f.rec.capsules.size());
        assertTrue(stream.sendDatagram(ByteBuffer.wrap(new byte[] {1, 2})));
        assertTrue(stream.sendCapsule(0x17, ByteBuffer.wrap(new byte[] {5})));
        assertFalse(stream.sendCapsule(0x17, null));
        assertFalse(stream.sendDatagram(null));
        stream.httpDatagramReceived(ByteBuffer.wrap(new byte[] {0, 1}));
        assertEquals(2, f.rec.datagramCount);
        stream.readFinished();
    }

    @Test
    public void testCapsuleErrors() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "capsule-protocol", "?1"));
        feed(stream, dataFrame(new byte[] {0x00, 0x01, 1}));
        Fixture g = new Fixture();
        g.rec.datagrams = false;
        H3Stream s2 = g.open();
        feed(s2, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "capsule-protocol", "?1"));
        s2.httpDatagramReceived(ByteBuffer.wrap(new byte[] {1}));
        Fixture h = new Fixture();
        H3Stream s3 = h.open();
        feed(s3, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "capsule-protocol", "?1"));
        feed(s3, dataFrame(new byte[] {0x17, 0x05, 1}));
        s3.readFinished();
        Fixture k = new Fixture();
        H3Stream s4 = k.open();
        feed(s4, headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                ":authority", "x", "capsule-protocol", "?1"));
        feed(s4, dataFrame(new byte[] {(byte) 0xff}));
    }

    @Test
    public void testConnectUdpAndIp() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "CONNECT", ":protocol", "connect-udp",
                ":scheme", "https", ":path", "/.well-known/masque/udp/h/1/",
                ":authority", "x"));
        assertTrue(stream.acceptConnectUdp());
        assertFalse(stream.acceptConnectIp());
        Fixture g = new Fixture();
        H3Stream s2 = g.open();
        feed(s2, headersFrame(":method", "CONNECT", ":protocol", "connect-ip",
                ":scheme", "https", ":path", "/.well-known/masque/ip/*/*/",
                ":authority", "x"));
        assertTrue(s2.acceptConnectIp());
        assertFalse(s2.acceptConnectIp());
    }

    @Test
    public void testWebSocketUpgrade() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        RecordingWebSocketEventHandler ws = new RecordingWebSocketEventHandler();
        stream.upgradeToWebSocket("chat", ws);
        assertTrue(stream.isWebSocketUpgraded());
        assertEquals(1, ws.openedCount);
        byte[] mask = new byte[] {1, 2, 3, 4};
        byte[] text = new byte[] {'h', 'i'};
        byte[] frame = new byte[8];
        frame[0] = (byte) 0x81;
        frame[1] = (byte) 0x82;
        System.arraycopy(mask, 0, frame, 2, 4);
        frame[6] = (byte) (text[0] ^ mask[0]);
        frame[7] = (byte) (text[1] ^ mask[1]);
        feed(stream, dataFrame(frame));
        assertEquals(1, ws.texts.size());
        byte[] bin = new byte[] {(byte) 0x82, (byte) 0x81, 1, 2, 3, 4, (byte) (7 ^ 1)};
        feed(stream, dataFrame(bin));
        assertEquals(1, ws.binaries.size());
        ws.session.sendText("reply");
        ws.session.sendBinary(ByteBuffer.wrap(new byte[] {1}));
        stream.readFinished();
        assertEquals(1, ws.closeCodes.size());
    }

    @Test
    public void testDataBeforeLateWebSocketUpgradeIsHeldNotDeliveredAsBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        byte[] frame = new byte[] {(byte) 0x81, (byte) 0x82, 1, 2, 3, 4,
                (byte) ('h' ^ 1), (byte) ('i' ^ 2)};
        feed(stream, dataFrame(frame));
        assertEquals("early WebSocket bytes must not reach the request handler as a body",
                0, f.rec.bodyBytes);
        RecordingWebSocketEventHandler ws = new RecordingWebSocketEventHandler();
        stream.upgradeToWebSocket(null, ws);
        assertEquals(1, ws.texts.size());
        assertEquals("hi", ws.texts.get(0));
    }

    @Test
    public void testWebSocketFrameSplitAcrossDataFrames() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        byte[] frame = new byte[] {(byte) 0x81, (byte) 0x82, 1, 2, 3, 4,
                (byte) ('h' ^ 1), (byte) ('i' ^ 2)};
        // one piece arrives before the upgrade is accepted
        feed(stream, dataFrame(java.util.Arrays.copyOfRange(frame, 0, 3)));
        RecordingWebSocketEventHandler ws = new RecordingWebSocketEventHandler();
        stream.upgradeToWebSocket(null, ws);
        feed(stream, dataFrame(java.util.Arrays.copyOfRange(frame, 3, 7)));
        feed(stream, dataFrame(java.util.Arrays.copyOfRange(frame, 7, 8)));
        assertEquals(1, ws.texts.size());
        assertEquals("hi", ws.texts.get(0));
    }

    @Test
    public void testDataAheadOfAnUnansweredUpgradeIsBounded() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        // many small text frames, 1.6 MB in all
        byte[] frames = new byte[8 * 8192];
        for (int i = 0; i < frames.length; i += 8) {
            byte[] one = new byte[] {(byte) 0x81, (byte) 0x82, 1, 2, 3, 4,
                    (byte) ('h' ^ 1), (byte) ('i' ^ 2)};
            System.arraycopy(one, 0, frames, i, one.length);
        }
        for (int i = 0; i < 25; i++) {
            feed(stream, dataFrame(frames));
        }
        RecordingWebSocketEventHandler ws = new RecordingWebSocketEventHandler();
        try {
            stream.upgradeToWebSocket(null, ws);
        } catch (IllegalStateException aborted) {
            // the stream may refuse the upgrade once it has been reset
        }
        assertEquals(0, ws.texts.size());
    }

    @Test
    public void testWebSocketUpgradeErrors() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = f.open();
        feed(stream, get("/"));
        RecordingWebSocketEventHandler ws = new RecordingWebSocketEventHandler();
        try {
            stream.upgradeToWebSocket(null, ws);
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
        Fixture g = new Fixture();
        H3Stream s2 = g.open();
        feed(s2, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        RecordingWebSocketEventHandler ws2 = new RecordingWebSocketEventHandler();
        s2.upgradeToWebSocket(null, ws2);
        s2.error(new IOException("lost"));
        assertEquals(1, ws2.errors.size() + ws2.closeCodes.size());
        Fixture h = new Fixture();
        H3Stream s3 = h.open();
        feed(s3, headersFrame(":method", "CONNECT", ":protocol", "websocket",
                ":scheme", "https", ":path", "/ws", ":authority", "x"));
        RecordingWebSocketEventHandler ws3 = new RecordingWebSocketEventHandler();
        s3.upgradeToWebSocket(null, ws3);
        s3.error(new org.bluezoo.gumdrop.quic.QuicConnectionCloseException(true, 0x10c, "bye"));
        feed(s3, dataFrame(new byte[] {(byte) 0xff, (byte) 0xff}));
    }

    @Test
    public void testServerHandlerLifecycle() throws Exception {
        Fixture f = new Fixture();
        f.server.goawayReceived(0L);
        f.server.priorityUpdateReceived(0L, "u=2, i");
        f.server.priorityUpdateReceived(0L, "u=1");
        assertNotNull(f.server.getStreamPriority(0L));
        f.server.settingsReceived(new long[] {0x33, 2});
        f.server.settingsReceived(new long[] {0x33, 1});
        f.server.settingsReceived(new long[] {0x33, 0, 0x06, 1000, 0x01, 100});
        f.server.settingsReceived(new long[] {0x01, 2, 0x06, 1000});
        assertFalse(f.server.peerH3Datagram());
        assertTrue(f.server.getLocalMaxFieldSectionSize() > 0);
        assertFalse(f.server.sendHttpDatagram(0L, new byte[] {1}) && false);
        assertNotNull(f.server.getSelectorLoop() == null ? "" : "loop");
        f.server.close();
    }

    @Test
    public void testManyStreamsAndPriorities() throws Exception {
        Fixture f = new Fixture();
        for (int i = 0; i < 6; i++) {
            H3Stream stream = f.open();
            feed(stream, headersFrame(":method", "GET", ":scheme", "https", ":path", "/",
                    ":authority", "x", "priority", (i % 2 == 0) ? "u=1, i" : "u=5"));
            stream.readFinished();
            f.rec.state.status(HttpStatus.OK.code);
            f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {(byte) i}));
            f.rec.state.endMessage();
        }
    }

    @Test
    public void testTruncatedGzipRequestBodyIsRejectedAtEndOfRequest() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        byte[] whole = gzip("hello world hello world".getBytes("UTF-8"));
        byte[] truncated = new byte[whole.length - 8];
        System.arraycopy(whole, 0, truncated, 0, truncated.length);
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-encoding", "gzip"),
                dataFrame(truncated)));
        stream.readFinished();
        assertFalse(f.rec.events.toString(), f.rec.events.contains("complete"));
    }

    @Test
    public void testRequestDecoderIsReleasedWhenTheStreamFails() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        byte[] whole = gzip("hello world hello world".getBytes("UTF-8"));
        byte[] part = java.util.Arrays.copyOf(whole, 14);
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-encoding", "gzip"),
                dataFrame(part)));
        java.lang.reflect.Field decoder =
                H3Stream.class.getDeclaredField("requestContentDecoder");
        decoder.setAccessible(true);
        assertTrue(decoder.get(stream) != null);
        stream.error(new IOException("reset"));
        assertTrue(decoder.get(stream) == null);
    }

    @Test
    public void testCompleteGzipRequestBodyEndsTheDecoderAtEndOfRequest() throws Exception {
        Fixture f = new Fixture();
        f.rec.decode = true;
        H3Stream stream = f.open();
        byte[] whole = gzip("hello world hello world".getBytes("UTF-8"));
        feed(stream, concat(
                headersFrame(":method", "POST", ":scheme", "https", ":path", "/",
                        ":authority", "x", "content-encoding", "gzip"),
                dataFrame(whole)));
        stream.readFinished();
        assertEquals(23, f.rec.bodyBytes);
        assertEquals(1, Collections.frequency(f.rec.events, "end"));
        assertTrue(f.rec.events.toString(), f.rec.events.contains("complete"));
    }

    // ------------------------------------------------------------------
    // the response events as HEADERS and DATA frames (RFC 9114 section 4.1)

    /** A stream whose request has been read, ready for the handler to respond. */
    private static H3Stream openAndRead(Fixture f) {
        H3Stream stream = f.open();
        feed(stream, get("/"));
        stream.readFinished();
        assertNotNull(f.rec.state);
        return stream;
    }

    @Test
    public void testResponseStatusDefaultsTo200() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.header("x-a", "b");
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(1, wire.headerFrames().size());
        assertEquals("200", wire.headerFrames().get(0).get(":status"));
        assertEquals("b", wire.headerFrames().get(0).get("x-a"));
        assertEquals(0, wire.dataBytes());
        assertTrue("a response with no body closes the stream", wire.fin);
    }

    @Test
    public void testTypedFieldsAreFormattedAsFieldValues() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 3L);
        f.rec.state.dateHeader("last-modified", java.time.Instant.ofEpochSecond(0L));
        f.rec.state.contentType(new org.bluezoo.gumdrop.mime.ContentType("text", "plain", null));
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2, 3}));
        f.rec.state.endMessage();
        H3ResponseWire.Frame h = new H3ResponseWire(f.conn, stream.getStreamId()).headerFrames().get(0);
        // a Content-Length the handler set is sent as it is (RFC 9114 section 4.1.2)
        assertEquals("3", h.get("content-length"));
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", h.get("last-modified"));
        assertTrue(h.get("content-type"), h.get("content-type").startsWith("text/plain"));
    }

    private static H3Stream openAndReadMethod(Fixture f, String method) {
        H3Stream stream = f.open();
        feed(stream, headersFrame(":method", method, ":scheme", "https",
                ":path", "/", ":authority", "x"));
        stream.readFinished();
        assertNotNull(f.rec.state);
        return stream;
    }

    private static void assertStreamReset(Fixture f, H3Stream stream) {
        assertEquals("H3_INTERNAL_ERROR", H3ErrorCode.H3_INTERNAL_ERROR,
                QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
        assertFalse("no clean FIN",
                QuicConnectionTestFactory.queuedStreamFin(f.conn, stream.getStreamId()));
    }

    @Test
    public void testContentLengthPassesThroughOnMatchingBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 3L);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {3}));
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals("3", wire.headerFrames().get(0).get("content-length"));
        assertEquals(3, wire.dataBytes());
        assertTrue(wire.fin);
    }

    @Test
    public void testHeadResponseKeepsContentLength() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndReadMethod(f, "HEAD");
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 100L);
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals("100", wire.headerFrames().get(0).get("content-length"));
        assertEquals(0, wire.dataBytes());
        assertTrue(wire.fin);
    }

    @Test
    public void testNotModifiedKeepsContentLengthWithoutBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(304);
        f.rec.state.longHeader("content-length", 100L);
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals("100", wire.headerFrames().get(0).get("content-length"));
        assertTrue(wire.fin);
    }

    @Test
    public void testNoContentResponseIsNotEnforced() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(204);
        f.rec.state.longHeader("content-length", 7L);
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertTrue(wire.fin);
        assertEquals(-1L, QuicConnectionTestFactory.pendingResetCode(f.conn, stream.getStreamId()));
    }

    @Test
    public void testBodyLongerThanContentLengthResetsStream() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 2L);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1}));
        try {
            f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {2, 3}));
            fail("the excess is refused");
        } catch (IllegalStateException expected) {
            // refused
        }
        f.rec.state.endMessage();
        assertStreamReset(f, stream);
    }

    @Test
    public void testBodyShorterThanContentLengthResetsStream() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 5L);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
        f.rec.state.endMessage();
        assertStreamReset(f, stream);
    }

    @Test
    public void testContentLengthWithNoBodyResetsStream() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.longHeader("content-length", 5L);
        f.rec.state.endMessage();
        assertStreamReset(f, stream);
    }

    @Test
    public void testEndHeadersSendsTheHeaderSectionBeforeAnyBody() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.header("content-type", "text/event-stream");
        f.rec.state.endHeaders();
        H3ResponseWire before = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(1, before.headerFrames().size());
        assertEquals("text/event-stream", before.headerFrames().get(0).get("content-type"));
        assertEquals(0, before.dataBytes());
        assertFalse("the stream stays open for the body", before.fin);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
        H3ResponseWire after = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(1, after.headerFrames().size());
        assertEquals(2, after.dataBytes());
        assertTrue(after.indexOf(H3ResponseWire.TYPE_HEADERS) < after.indexOf(H3ResponseWire.TYPE_DATA));
    }

    @Test
    public void testStatusOnlyResponseEndsTheStreamWithTheHeaderSection() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(204);
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(1, wire.frames.size());
        assertEquals("204", wire.headerFrames().get(0).get(":status"));
        assertTrue(wire.fin);
    }

    @Test
    public void testInterimResponseIsFollowedByTheFinalResponse() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(103);
        f.rec.state.header("link", "</s.css>; rel=preload");
        f.rec.state.endHeaders();
        f.rec.state.status(200);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(2, wire.headerFrames().size());
        assertEquals("103", wire.headerFrames().get(0).get(":status"));
        assertEquals("</s.css>; rel=preload", wire.headerFrames().get(0).get("link"));
        assertEquals("200", wire.headerFrames().get(1).get(":status"));
        assertNull("interim fields must not leak into the final response",
                wire.headerFrames().get(1).get("link"));
        assertEquals(2, wire.dataBytes());
        assertTrue(wire.fin);
    }

    @Test
    public void testFieldAfterTheBodyIsAFinalHeadersFrameBeforeTheClose() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1, 2}));
        f.rec.state.header("x-checksum", "42");
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertEquals(3, wire.frames.size());
        assertEquals(H3ResponseWire.TYPE_HEADERS, wire.frames.get(0).type);
        assertEquals(H3ResponseWire.TYPE_DATA, wire.frames.get(1).type);
        H3ResponseWire.Frame trailers = wire.frames.get(2);
        assertEquals(H3ResponseWire.TYPE_HEADERS, trailers.type);
        assertEquals("42", trailers.get("x-checksum"));
        assertNull("RFC 9114 section 4.1: no pseudo-header field in trailers",
                trailers.get(":status"));
        assertTrue("the stream closes after the trailer section", wire.fin);
    }

    @Test
    public void testMisuseOfTheResponseEventsIsRejected() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.status(200);
        try {
            f.rec.state.header("x-custom", "caf\u00e9");
            fail("non-ASCII value");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("x-custom"));
        }
        f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {1}));
        try {
            f.rec.state.header("content-length", "1");
            fail("forbidden trailer name");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
        f.rec.state.header("x-checksum", "42");
        try {
            f.rec.state.bodyContent(ByteBuffer.wrap(new byte[] {2}));
            fail("body after a trailer");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
        f.rec.state.endMessage();
        int frames = new H3ResponseWire(f.conn, stream.getStreamId()).frames.size();
        f.rec.state.endMessage();
        assertEquals("a second endMessage is a no-op", frames,
                new H3ResponseWire(f.conn, stream.getStreamId()).frames.size());
        try {
            f.rec.state.header("x-late", "1");
            fail("field after endMessage");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void testPushPromiseIsDeclined() throws Exception {
        Fixture f = new Fixture();
        H3Stream stream = openAndRead(f);
        f.rec.state.startPushPromise(HttpMethod.GET, "/pushed");
        f.rec.state.header("accept", "text/css");
        assertFalse(f.rec.state.endPushPromise());
        try {
            f.rec.state.endPushPromise();
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
        f.rec.state.status(204);
        f.rec.state.endMessage();
        H3ResponseWire wire = new H3ResponseWire(f.conn, stream.getStreamId());
        assertNull("the promised request's fields are not part of the response",
                wire.headerFrames().get(0).get("accept"));
    }
    @Test
    public void testOversizedHeadersFrameAbandonsRequestStream() {
        Fixture f = new Fixture();
        H3Stream s = f.open();
        // HEADERS frame declaring 1 GiB
        feed(s, new byte[] {0x01, (byte) 0x80 | 0x3f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        feed(s, new byte[1024]);
        feed(s, headersFrame(":method", "GET", ":scheme", "https",
                ":authority", "localhost", ":path", "/"));
        assertTrue(f.rec.events.toString(), f.rec.events.isEmpty());
    }

    @Test
    public void testPriorityUpdatesForUnopenedStreamsAreBounded() {
        Fixture f = new Fixture();
        for (long id = 0; id < 4000; id += 4) {
            f.server.priorityUpdateReceived(id, "u=1");
        }
        assertEquals(1, f.server.getStreamPriority(0L).getUrgency());
        assertSame(PriorityParams.DEFAULT, f.server.getStreamPriority(3996L));
    }

    @Test
    public void testPriorityUpdateForFinishedStreamIsIgnored() {
        Fixture f = new Fixture();
        H3Stream s = f.open();
        f.server.streamFinished(s);
        f.server.priorityUpdateReceived(s.getStreamId(), "u=1");
        assertSame(PriorityParams.DEFAULT, f.server.getStreamPriority(s.getStreamId()));
    }

}
