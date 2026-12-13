/*
 * ServletNonBlockingIOTest.java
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

package org.bluezoo.gumdrop.servlet;

import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpVersion;

import org.bluezoo.gumdrop.testsupport.MessageEvents;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.ReadListener;
import jakarta.servlet.WriteListener;

import static org.junit.Assert.*;

/**
 * Tests ReadListener/WriteListener wiring to the HTTP I/O layer.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ServletNonBlockingIOTest {

    @Test
    public void testReadListenerRequiresAsync() throws Exception {
        Request request = newRequest(new StubHTTPResponseState());
        try {
            request.getInputStream().setReadListener(new ReadListener() {
                @Override public void onDataAvailable() { }
                @Override public void onAllDataRead() { }
                @Override public void onError(Throwable t) { }
            });
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("async"));
        }
    }

    @Test
    public void testReadListenerNotifiedWhenDataArrives() throws Exception {
        StubHTTPResponseState state = new StubHTTPResponseState();
        RequestBodyStream body = new RequestBodyStream();
        Request request = newRequest(state, body);
        request.startAsync();

        AtomicInteger dataAvailable = new AtomicInteger();
        request.getInputStream().setReadListener(new ReadListener() {
            @Override public void onDataAvailable() {
                dataAvailable.incrementAndGet();
            }
            @Override public void onAllDataRead() { }
            @Override public void onError(Throwable t) {
                fail(t.toString());
            }
        });

        body.offer("chunk".getBytes(StandardCharsets.UTF_8));
        request.in.dispatchDataAvailable();
        assertTrue(dataAvailable.get() >= 1);
        assertTrue(request.getInputStream().isReady());
        assertFalse(request.getInputStream().isFinished());
    }

    @Test
    public void testReadListenerOnAllDataReadAfterDrain() throws Exception {
        RequestBodyStream body = new RequestBodyStream();
        Request request = newRequest(new StubHTTPResponseState(), body);
        request.startAsync();

        AtomicBoolean allRead = new AtomicBoolean();
        request.getInputStream().setReadListener(new ReadListener() {
            @Override public void onDataAvailable() throws IOException {
                byte[] buf = new byte[64];
                while (request.getInputStream().isReady()) {
                    if (request.getInputStream().read(buf) <= 0) {
                        break;
                    }
                }
            }
            @Override public void onAllDataRead() {
                allRead.set(true);
            }
            @Override public void onError(Throwable t) {
                fail(t.toString());
            }
        });

        body.offer("done".getBytes(StandardCharsets.UTF_8));
        body.finish();
        request.in.dispatchDataAvailable();
        assertTrue(allRead.get());
        assertTrue(request.getInputStream().isFinished());
    }

    @Test
    public void testReadNonBlockingThrowsWhenNotReady() throws Exception {
        RequestBodyStream body = new RequestBodyStream();
        Request request = newRequest(new StubHTTPResponseState(), body);
        request.startAsync();
        request.getInputStream().setReadListener(new ReadListener() {
            @Override public void onDataAvailable() { }
            @Override public void onAllDataRead() { }
            @Override public void onError(Throwable t) { fail(t.toString()); }
        });

        try {
            request.getInputStream().read();
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("not ready")
                    || expected.getMessage().contains("Read not ready"));
        }
    }

    @Test
    public void testReadNonBlockingReturnsAvailableBytes() throws Exception {
        RequestBodyStream body = new RequestBodyStream();
        body.offer("xy".getBytes(StandardCharsets.UTF_8));
        Request request = newRequest(new StubHTTPResponseState(), body);
        request.startAsync();
        request.getInputStream().setReadListener(new ReadListener() {
            @Override public void onDataAvailable() { }
            @Override public void onAllDataRead() { }
            @Override public void onError(Throwable t) { fail(t.toString()); }
        });

        byte[] buf = new byte[8];
        assertEquals(2, request.getInputStream().read(buf, 0, buf.length));
        assertEquals('x', (char) buf[0]);
        assertEquals('y', (char) buf[1]);
    }

    @Test
    public void testHandlerRequestBodyContentNotifiesReadListener() throws Exception {
        StubHTTPResponseState state = new StubHTTPResponseState();
        Container service = new Container();
        ServletHandler handler = new ServletHandler(service, state, 8192);
        ServletHeaders h = new ServletHeaders();
        h.add(":method", "POST");
        h.add(":path", "/upload");
        MessageEvents.headers(handler, h);

        Request request = handler.getRequest();
        assertNotNull(request);
        request.startAsync();
        AtomicInteger dataAvailable = new AtomicInteger();
        request.getInputStream().setReadListener(new ReadListener() {
            @Override public void onDataAvailable() {
                dataAvailable.incrementAndGet();
            }
            @Override public void onAllDataRead() { }
            @Override public void onError(Throwable t) {
                fail(t.toString());
            }
        });

        handler.bodyContent(ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8)));
        assertTrue(dataAvailable.get() >= 1);
    }

    @Test
    public void testResponseOutputStreamTransfersBufferOwnership() throws Exception {
        final AtomicReference<ByteBuffer> received = new AtomicReference<ByteBuffer>();
        StubHTTPResponseState state = new StubHTTPResponseState() {
            @Override
            public void bodyContent(ByteBuffer data) {
                received.set(data);
                data.position(data.limit());
            }
        };
        Container service = new Container();
        StubServletHandler handler = new StubServletHandler(service, state);
        Request request = new Request(handler, 128, "GET", "/t", new ServletHeaders(),
                new RequestBodyStream());
        Response response = new Response(handler, request, 128);
        bindHandlerState(handler, state, request, response);

        ResponseOutputStream out = new ResponseOutputStream(response, 128);
        Field bufField = ResponseOutputStream.class.getDeclaredField("buf");
        bufField.setAccessible(true);
        ByteBuffer flushedBuffer = (ByteBuffer) bufField.get(out);
        byte[] payload = "payload-data".getBytes(StandardCharsets.UTF_8);
        out.write(payload);
        out.flush();

        assertSame(flushedBuffer, received.get());
        // the transport has taken it all: go back over what it took
        ByteBuffer taken = received.get().duplicate();
        taken.flip();
        assertEquals(payload.length, taken.remaining());
        byte[] actual = new byte[payload.length];
        taken.get(actual);
        assertArrayEquals(payload, actual);
    }

    @Test
    public void testWriteListenerRequiresAsync() throws Exception {
        StubHTTPResponseState state = new StubHTTPResponseState();
        Container service = new Container();
        StubServletHandler handler = new StubServletHandler(service, state);
        Request request = new Request(handler, 8192, "GET", "/t", new ServletHeaders(),
                new RequestBodyStream());
        Response response = new Response(handler, request, 8192);
        ServletOutputStreamWrapper wrapper =
                new ServletOutputStreamWrapper(response, new java.io.ByteArrayOutputStream());
        try {
            wrapper.setWriteListener(new WriteListener() {
                @Override public void onWritePossible() { }
                @Override public void onError(Throwable t) { }
            });
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("async"));
        }
    }

    @Test
    public void testWriteListenerIsReadyReflectsTransportBackpressure() throws Exception {
        BackpressureState state = new BackpressureState(5 * 1024 * 1024);
        Container service = new Container();
        StubServletHandler handler = new StubServletHandler(service, state);
        Request request = new Request(handler, 8192, "GET", "/t", new ServletHeaders(),
                new RequestBodyStream());
        Response response = new Response(handler, request, 8192);
        bindHandlerState(handler, state, request, response);
        request.startAsync();

        ServletOutputStreamWrapper out =
                (ServletOutputStreamWrapper) response.getOutputStream();
        assertFalse(out.isReady());

        AtomicBoolean notified = new AtomicBoolean();
        out.setWriteListener(new WriteListener() {
            @Override public void onWritePossible() {
                notified.set(true);
            }
            @Override public void onError(Throwable t) {
                fail(t.toString());
            }
        });
        assertFalse(notified.get());

        state.pendingBytes = 0;
        response.notifyWritePossible();
        assertTrue(out.isReady());
        assertTrue(notified.get());
    }

    @Test
    public void oneLargeWriteWhileReadyIsAcceptedWhole() throws Exception {
        final AtomicReference<Integer> received =
                new AtomicReference<Integer>(Integer.valueOf(0));
        BackpressureState state = new BackpressureState(0) {
            @Override
            public void bodyContent(ByteBuffer data) {
                // taken, and waiting to be sent: nothing drains
                pendingBytes += data.remaining();
                received.set(Integer.valueOf(received.get().intValue() + data.remaining()));
                data.position(data.limit());
            }

            @Override
            public void onWritable(Runnable callback) {
                // nothing drains, so nothing is ever called back
            }
        };
        Container service = new Container();
        StubServletHandler handler = new StubServletHandler(service, state);
        Request request = new Request(handler, 8192, "GET", "/t", new ServletHeaders(),
                new RequestBodyStream());
        Response response = new Response(handler, request, 8192);
        bindHandlerState(handler, state, request, response);
        request.startAsync();
        ServletOutputStreamWrapper out =
                (ServletOutputStreamWrapper) response.getOutputStream();
        out.setWriteListener(new WriteListener() {
            @Override public void onWritePossible() { }
            @Override public void onError(Throwable t) {
                fail(t.toString());
            }
        });
        assertTrue(out.isReady());

        out.write(new byte[3 * 1024 * 1024]);

        assertFalse(out.isReady());
        // all but what the response buffer still holds
        assertTrue(received.get().intValue() >= 3 * 1024 * 1024 - 8192);
    }

    private static Request newRequest(StubHTTPResponseState state) throws Exception {
        return newRequest(state, new RequestBodyStream());
    }

    private static Request newRequest(StubHTTPResponseState state, RequestBodyStream body)
            throws Exception {
        Container service = new Container();
        StubServletHandler handler = new StubServletHandler(service, state);
        return new Request(handler, 8192, "GET", "/test", new ServletHeaders(), body);
    }

    private static void bindHandlerState(ServletHandler handler, HttpResponse state,
            Request request, Response response) throws Exception {
        java.lang.reflect.Field stateField = ServletHandler.class.getDeclaredField("state");
        stateField.setAccessible(true);
        stateField.set(handler, state);
        java.lang.reflect.Field requestField = ServletHandler.class.getDeclaredField("request");
        requestField.setAccessible(true);
        requestField.set(handler, request);
        java.lang.reflect.Field responseField = ServletHandler.class.getDeclaredField("response");
        responseField.setAccessible(true);
        responseField.set(handler, response);
    }

    private static final class StubServletHandler extends ServletHandler {
        private final HttpResponse stubState;

        StubServletHandler(Container service, HttpResponse stubState) {
            super(service, stubState, 8192);
            this.stubState = stubState;
        }

        @Override
        HttpResponse getState() {
            return stubState;
        }
    }

    private static class BackpressureState extends StubHTTPResponseState {
        volatile int pendingBytes;

        BackpressureState(int pendingBytes) {
            this.pendingBytes = pendingBytes;
        }

        @Override
        public int pendingResponseBytes() {
            return pendingBytes;
        }
    }

    private static class StubHTTPResponseState implements HttpResponse {
        @Override public java.net.SocketAddress getRemoteAddress() {
            return new java.net.InetSocketAddress("127.0.0.1", 54321);
        }
        @Override public java.net.SocketAddress getLocalAddress() {
            return new java.net.InetSocketAddress("127.0.0.1", 8080);
        }
        @Override public boolean isSecure() { return false; }
        @Override public org.bluezoo.gumdrop.SecurityInfo getSecurityInfo() { return null; }
        @Override public HttpVersion getVersion() { return HttpVersion.HTTP_2_0; }
        @Override public String getScheme() { return "http"; }
        @Override public org.bluezoo.gumdrop.SelectorLoop getSelectorLoop() { return null; }
        @Override public java.security.Principal getPrincipal() { return null; }
        @Override public void status(int code) { }
        @Override public void header(String name, ByteBuffer rawValue) { }
        @Override public void endHeaders() { }
        @Override public void bodyContent(ByteBuffer data) { data.position(data.limit()); }
        @Override public void endMessage() { }
        @Override public void execute(Runnable task) { task.run(); }
        @Override public void onWritable(Runnable callback) {
            if (callback != null) {
                callback.run();
            }
        }
        @Override public void pauseRequestBody() { }
        @Override public void resumeRequestBody() { }
        @Override public void startPushPromise(org.bluezoo.gumdrop.http.HttpMethod method, String target) { }
        @Override public boolean endPushPromise() { return false; }
        @Override public void upgradeToWebSocket(String protocol,
                org.bluezoo.gumdrop.websocket.WebSocketEventHandler handler) { }
        @Override public void cancel() { }
        @Override public int pendingResponseBytes() { return 0; }
    }
}
