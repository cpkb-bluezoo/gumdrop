/*
 * HttpClientQueuedRequestIntegrationTest.java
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
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 * An HTTP/2 request made while the server's concurrent stream limit is
 * reached waits for a stream. Its body and its end wait with it.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HttpClientQueuedRequestIntegrationTest extends AbstractServerIntegrationTest {

    private static final int PORT = 18097;

    private final AtomicReference<Endpoint> connection = new AtomicReference<Endpoint>();
    private HttpClientProtocolHandler protocol;

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        return Collections.singletonList(HttpServer.compose()
                .listener(new Http2Listener()
                        .port(PORT)
                        .addresses(InetAddress.getByName("::1"))
                        .maxConcurrentStreams(1))
                .streamHandler(new HttpStreamHandler() {
                    @Override
                    public HttpRequestHandler openStream(HttpResponse state) {
                        return CollectingRequestHandler.bind(new Counter(), state);
                    }
                })
                .server());
    }

    /** Answers with the number of body bytes received. */
    private static final class Counter extends CollectingRequestHandler {
        private long received;

        @Override
        public void headers(HttpResponse state, List<Header> headers) {
        }

        @Override
        public void startRequestBody(HttpResponse state) {
        }

        @Override
        public void requestBodyContent(HttpResponse state, ByteBuffer data) {
            received += data.remaining();
            data.position(data.limit());
        }

        @Override
        public void endRequestBody(HttpResponse state) {
        }

        @Override
        public void requestComplete(HttpResponse state) {
            state.status(200);
            state.bodyContent(ByteBuffer.wrap(
                    Long.toString(received).getBytes(StandardCharsets.US_ASCII)));
            state.endMessage();
        }
    }

    /** Collects a response, saying when it has ended or failed. */
    private static final class Outcome extends DefaultHttpResponseHandler {
        final CountDownLatch done = new CountDownLatch(1);
        final StringBuilder body = new StringBuilder();
        private String failure;

        @Override
        public void bodyContent(ByteBuffer data) {
            body.append(StandardCharsets.US_ASCII.decode(data));
        }

        @Override
        public void endMessage() {
            done.countDown();
        }

        @Override
        public void failed(Exception cause) {
            failure = String.valueOf(cause.getMessage());
            done.countDown();
        }

        String await() throws InterruptedException {
            assertTrue("no response", done.await(10, TimeUnit.SECONDS));
            return failure != null ? failure : body.toString();
        }
    }

    @Test
    public void aSmallBodyWrittenWhileWaitingIsSent() throws Exception {
        requestWhileWaiting(5);
    }

    @Test
    public void aLargeBodyWrittenWhileWaitingIsSent() throws Exception {
        requestWhileWaiting(1024 * 1024);
    }

    private void requestWhileWaiting(final int size) throws Exception {
        TcpTransportFactory factory = new TcpTransportFactory();
        factory.start();
        final CountDownLatch connected = new CountDownLatch(1);
        protocol = new HttpClientProtocolHandler(new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
                connection.set(endpoint);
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
        protocol.setH2WithPriorKnowledge(true);
        new ClientEndpoint(factory, gumdrop.nextWorkerLoop(), "::1", PORT)
                .connect(gumdrop, protocol);
        assertTrue(connected.await(5, TimeUnit.SECONDS));

        // so that the server's settings have arrived
        final Outcome first = new Outcome();
        connection.get().execute(new Runnable() {
            @Override
            public void run() {
                protocol.get("/", first).endMessage();
            }
        });
        assertEquals("0", first.await());

        final AtomicReference<Integer> takenWhileWaiting = new AtomicReference<Integer>();
        final Outcome holder = new Outcome();
        final Outcome waiter = new Outcome();
        connection.get().execute(new Runnable() {
            @Override
            public void run() {
                HttpRequest holding = protocol.post("/", holder);
                holding.endHeaders();
                final HttpRequest waiting = protocol.post("/", waiter);
                final ByteBuffer data = ByteBuffer.wrap(new byte[size]);
                waiting.bodyContent(data);
                takenWhileWaiting.set(Integer.valueOf(data.position()));
                new Runnable() {
                    @Override
                    public void run() {
                        waiting.bodyContent(data);
                        if (data.hasRemaining()) {
                            waiting.onWritable(this);
                        } else {
                            waiting.endMessage();
                        }
                    }
                }.run();
                holding.endMessage();
            }
        });
        assertEquals("0", holder.await());
        assertEquals(Integer.valueOf(0), takenWhileWaiting.get());
        assertEquals(Integer.toString(size), waiter.await());
        protocol.close();
    }
}
