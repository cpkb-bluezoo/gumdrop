/*
 * H2ConnectUdpResponseHandlerTest.java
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

package org.bluezoo.gumdrop.http.client;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.http.Capsule;
import org.bluezoo.gumdrop.http.CapsuleParser;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.HttpDatagramContext;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link H2ConnectUdpResponseHandler} -- issue #397's RFC 9298
 * CONNECT-UDP client over HTTP/2: acceptance, inbound datagram delivery
 * from capsule-framed DATA frames, outbound {@link
 * ConnectUdpSession#sendDatagram} producing correctly capsule-framed
 * request body bytes, and a rejected request.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class H2ConnectUdpResponseHandlerTest {

    @Test
    public void testAcceptedRequestOpensAndDeliversInboundDatagram() throws Exception {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        MockHTTPRequest request = new MockHTTPRequest();
        H2ConnectUdpResponseHandler handler = new H2ConnectUdpResponseHandler(request, eventHandler);

        handler.status(HttpStatus.OK.code);
        handler.endHeaders();
        assertNotNull("opened() should have been called", eventHandler.session);

        byte[] udpPayload = "hello-target".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer contextEncoded =
                HttpDatagramContext.encode(HttpDatagramContext.REGISTERED_CONTEXT_ID, ByteBuffer.wrap(udpPayload));
        byte[] contextBytes = new byte[contextEncoded.remaining()];
        contextEncoded.get(contextBytes);
        byte[] capsuleBytes = Capsule.datagram(contextBytes).encode();

        handler.bodyContent(ByteBuffer.wrap(capsuleBytes));

        assertNotNull("datagramReceived() should have been called", eventHandler.lastDatagram);
        byte[] delivered = new byte[eventHandler.lastDatagram.remaining()];
        eventHandler.lastDatagram.get(delivered);
        assertArrayEquals(udpPayload, delivered);
    }

    @Test
    public void testSendDatagramProducesCorrectlyFramedCapsuleOnRequestBody() throws Exception {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        MockHTTPRequest request = new MockHTTPRequest();
        H2ConnectUdpResponseHandler handler = new H2ConnectUdpResponseHandler(request, eventHandler);

        handler.status(HttpStatus.OK.code);
        handler.endHeaders();
        assertNotNull(eventHandler.session);

        byte[] udpPayload = "to-target".getBytes(StandardCharsets.US_ASCII);
        eventHandler.session.sendDatagram(ByteBuffer.wrap(udpPayload));

        assertEquals(1, request.sentChunks.size());
        CapsuleParser parser = new CapsuleParser();
        List<Capsule> capsules = parser.push(ByteBuffer.wrap(request.sentChunks.get(0)));
        assertEquals(1, capsules.size());
        assertEquals(Capsule.TYPE_DATAGRAM, capsules.get(0).getType());

        HttpDatagramContext decoded = HttpDatagramContext.decode(ByteBuffer.wrap(capsules.get(0).getValue()));
        assertEquals(HttpDatagramContext.REGISTERED_CONTEXT_ID, decoded.getContextId());
        byte[] decodedPayload = new byte[decoded.getPayload().remaining()];
        decoded.getPayload().get(decodedPayload);
        assertArrayEquals(udpPayload, decodedPayload);
    }

    private static ConnectUdpSession open(MockHTTPRequest request) {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        H2ConnectUdpResponseHandler handler =
                new H2ConnectUdpResponseHandler(request, eventHandler);
        handler.status(HttpStatus.OK.code);
        handler.endHeaders();
        return eventHandler.session;
    }

    @Test
    public void aDatagramThereIsNoRoomForIsDropped() throws Exception {
        MockHTTPRequest request = new MockHTTPRequest();
        ConnectUdpSession session = open(request);
        request.room = 0;
        session.sendDatagram(ByteBuffer.wrap(new byte[] { 1 }));
        request.room = Integer.MAX_VALUE;
        session.sendDatagram(ByteBuffer.wrap(new byte[] { 2 }));
        assertEquals("only the second is sent", 1, request.sentChunks.size());
    }

    @Test
    public void aPartlySentCapsuleIsFinishedAndLaterDatagramsDropped() throws Exception {
        MockHTTPRequest request = new MockHTTPRequest();
        ConnectUdpSession session = open(request);
        request.room = 3;
        session.sendDatagram(ByteBuffer.wrap("first".getBytes(StandardCharsets.US_ASCII)));
        session.sendDatagram(ByteBuffer.wrap("second".getBytes(StandardCharsets.US_ASCII)));
        session.close();
        assertTrue("not ended with a capsule part sent", !request.bodyEnded);

        request.room = Integer.MAX_VALUE;
        request.waiting.run();

        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        for (byte[] chunk : request.sentChunks) {
            sent.write(chunk);
        }
        List<Capsule> capsules = new CapsuleParser().push(ByteBuffer.wrap(sent.toByteArray()));
        assertEquals(1, capsules.size());
        assertTrue(request.bodyEnded);
    }

    @Test
    public void testCloseEndsTheRequestBody() throws Exception {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        MockHTTPRequest request = new MockHTTPRequest();
        H2ConnectUdpResponseHandler handler = new H2ConnectUdpResponseHandler(request, eventHandler);

        handler.status(HttpStatus.OK.code);
        handler.endHeaders();
        eventHandler.session.close();

        assertTrue("close() must end the underlying request body", request.bodyEnded);
    }

    @Test
    public void testEndResponseBodyNotifiesClosed() throws Exception {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        MockHTTPRequest request = new MockHTTPRequest();
        H2ConnectUdpResponseHandler handler = new H2ConnectUdpResponseHandler(request, eventHandler);

        handler.status(HttpStatus.OK.code);
        handler.endHeaders();
        handler.endMessage();

        assertTrue("closed() should have been called", eventHandler.closed);
    }

    @Test
    public void testRejectedRequestReportsErrorWithoutOpening() throws Exception {
        RecordingConnectUdpHandler eventHandler = new RecordingConnectUdpHandler();
        MockHTTPRequest request = new MockHTTPRequest();
        H2ConnectUdpResponseHandler handler = new H2ConnectUdpResponseHandler(request, eventHandler);

        handler.status(HttpStatus.FORBIDDEN.code);
        // A rejected Extended CONNECT still gets a startResponseBody()
        // call whenever the h2 stream isn't immediately closed -- the
        // "failed" guard must suppress opened() even so.
        handler.endHeaders();

        assertNotNull("error() should have been called", eventHandler.error);
        assertNull("opened() should not have been called", eventHandler.session);
    }

    private static class MockHTTPRequest implements HttpRequest {
        final List<byte[]> sentChunks = new ArrayList<byte[]>();
        boolean bodyEnded;
        int room = Integer.MAX_VALUE;
        Runnable waiting;

        @Override public void header(String name, ByteBuffer rawValue) { }
        @Override public void priority(int weight) { }
        @Override public void dependency(HttpRequest parent) { }
        @Override public void exclusive(boolean exclusive) { }
        @Override public void longHeader(String name, long value) { }
        @Override public void dateHeader(String name, java.time.Instant value) { }
        @Override public void contentType(org.bluezoo.gumdrop.mime.ContentType contentType) { }
        @Override public void contentDisposition(org.bluezoo.gumdrop.mime.ContentDisposition contentDisposition) { }
        @Override public void endHeaders() { }

        @Override
        public void bodyContent(ByteBuffer data) {
            int remaining = Math.min(data.remaining(), room);
            if (remaining == 0) {
                return;
            }
            room -= remaining;
            byte[] bytes = new byte[remaining];
            data.get(bytes);
            sentChunks.add(bytes);
        }

        @Override
        public void pauseResponseBody() {
        }
        
        @Override
        public void resumeResponseBody() {
        }

        @Override public void onWritable(Runnable callback) { waiting = callback; }

        @Override
        public void endMessage() {
            bodyEnded = true;
        }

        @Override
        public void cancel() { }
    }

    private static class RecordingConnectUdpHandler implements ConnectUdpEventHandler {
        ConnectUdpSession session;
        ByteBuffer lastDatagram;
        boolean closed;
        Throwable error;

        @Override
        public void opened(ConnectUdpSession session) {
            this.session = session;
        }

        @Override
        public void datagramReceived(ByteBuffer payload) {
            this.lastDatagram = payload;
        }

        @Override
        public void closed() {
            this.closed = true;
        }

        @Override
        public void error(Throwable cause) {
            this.error = cause;
        }
    }
}
