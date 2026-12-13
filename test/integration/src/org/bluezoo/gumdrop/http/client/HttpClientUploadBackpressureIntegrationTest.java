/*
 * HttpClientUploadBackpressureIntegrationTest.java
 * Copyright (C) 2025 Chris Burdess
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

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.bluezoo.gumdrop.AbstractServerIntegrationTest;
import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.HttpServer;
import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.http.server.HttpRequestHandler;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.server.HttpStreamHandler;
import org.bluezoo.gumdrop.testsupport.CollectingRequestHandler;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * An HTTP/1.1 or HTTP/2 upload far larger than a connection will hold unsent, written
 * as {@link HttpRequest#bodyContent} finds room for it.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HttpClientUploadBackpressureIntegrationTest extends AbstractServerIntegrationTest {

    private static final int PORT = 18095;
    private static final int SIZE = 16 * 1024 * 1024;

    private final AtomicLong received = new AtomicLong();
    private final AtomicLong sum = new AtomicLong();

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        return Collections.singletonList(HttpServer.compose()
                .listener(new Http2Listener()
                        .port(PORT)
                        .addresses(InetAddress.getByName("::1")))
                .streamHandler(new HttpStreamHandler() {
                    @Override
                    public HttpRequestHandler openStream(HttpResponse state) {
                        return CollectingRequestHandler.bind(new Counter(), state);
                    }
                })
                .server());
    }

    private final class Counter extends CollectingRequestHandler {
        @Override
        public void headers(HttpResponse state, List<Header> headers) {
        }

        @Override
        public void startRequestBody(HttpResponse state) {
        }

        @Override
        public void requestBodyContent(HttpResponse state, ByteBuffer data) {
            while (data.hasRemaining()) {
                sum.addAndGet(data.get());
                received.incrementAndGet();
            }
        }

        @Override
        public void endRequestBody(HttpResponse state) {
        }

        @Override
        public void requestComplete(HttpResponse state) {
            state.status(200);
            state.endMessage();
        }
    }

    @Test
    public void aLargeHttp1BodyIsTakenAsThereIsRoomForIt() throws Exception {
        upload(false);
    }

    @Test
    public void aLargeHttp2BodyIsTakenAsThereIsRoomForIt() throws Exception {
        upload(true);
    }

    private void upload(boolean h2) throws Exception {
        TcpTransportFactory factory = new TcpTransportFactory();
        factory.start();
        final CountDownLatch connected = new CountDownLatch(1);
        HttpClientProtocolHandler protocol = new HttpClientProtocolHandler(new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
                connected.countDown();
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
            }

            @Override
            public void onError(Exception cause) {
                connected.countDown();
            }

            @Override
            public void onDisconnected() {
            }
        }, "::1", PORT, false);
        protocol.setH2cUpgradeEnabled(false);
        protocol.setH2WithPriorKnowledge(h2);
        new ClientEndpoint(factory, gumdrop.nextWorkerLoop(), "::1", PORT)
                .connect(gumdrop, protocol);
        assertTrue(connected.await(5, TimeUnit.SECONDS));

        byte[] body = new byte[SIZE];
        long expected = 0;
        for (int i = 0; i < SIZE; i++) {
            body[i] = (byte) (i % 251);
            expected += body[i];
        }
        final ByteBuffer data = ByteBuffer.wrap(body);
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> outcome = new AtomicReference<String>();
        final HttpRequest request = protocol.post("/", new DefaultHttpResponseHandler() {
            @Override
            public void endMessage() {
                outcome.compareAndSet(null, "complete");
                done.countDown();
            }

            @Override
            public void failed(Exception cause) {
                outcome.compareAndSet(null, "failed " + cause.getMessage());
                done.countDown();
            }
        });
        final AtomicInteger calls = new AtomicInteger();
        Runnable write = new Runnable() {
            @Override
            public void run() {
                calls.incrementAndGet();
                request.bodyContent(data);
                if (data.hasRemaining()) {
                    request.onWritable(this);
                } else {
                    request.endMessage();
                }
            }
        };
        write.run();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        protocol.close();

        assertEquals("complete", outcome.get());
        assertEquals(SIZE, received.get());
        assertEquals(expected, sum.get());
        assertTrue("taken in pieces, not at once: " + calls, calls.get() > 2);
    }
}
