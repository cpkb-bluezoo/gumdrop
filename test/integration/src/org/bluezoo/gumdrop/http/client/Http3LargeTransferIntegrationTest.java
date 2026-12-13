/*
 * HTTP3ClientIntegrationTest.java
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

import java.nio.file.Path;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.GumdropConfig;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TestTlsFiles;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.http.h3.Http3Listener;
import org.bluezoo.gumdrop.testsupport.CollectingResponseHandler;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.bluezoo.gumdrop.http.server.HttpRequestHandler;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.server.HttpStreamHandler;
import org.bluezoo.gumdrop.testsupport.CollectingRequestHandler;
import org.bluezoo.gumdrop.http.Header;
import java.util.List;
import org.junit.rules.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Bodies far larger than either end will hold, over HTTP/3, written as room
 * is found for them and, one way, paused repeatedly by the reader.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class Http3LargeTransferIntegrationTest {

    private static final int H3_PORT = 18447;
    private static final String TEST_HOST = "localhost";
    private static final int ASYNC_TIMEOUT_SECONDS = 30;
    private static final int SIZE = 16 * 1024 * 1024;

    @Rule
    public Timeout globalTimeout = Timeout.builder()
            .withTimeout(ASYNC_TIMEOUT_SECONDS * 2L, TimeUnit.SECONDS)
            .withLookingForStuckThread(true)
            .build();

    private static Gumdrop gumdrop;

    @BeforeClass
    public static void startServer() throws Exception {
        TestTlsFiles.assumeAvailable();
        Http3Listener listener = new Http3Listener();
        listener.port(H3_PORT);
        listener.addresses(java.net.InetAddress.getByName(TEST_HOST));
        listener.tls(TlsConfig.pem(Path.of(TestTlsFiles.certFile().toString()),
                Path.of(TestTlsFiles.keyFile().toString())));
        listener.streamHandler(new HttpStreamHandler() {
            @Override
            public HttpRequestHandler openStream(HttpResponse state) {
                return CollectingRequestHandler.bind(new Transfer(), state);
            }
        });
        gumdrop = Gumdrop.boot(GumdropConfig.create().workerThreads(2));
        gumdrop.addListener(listener);
    }

    @AfterClass
    public static void stopServer() throws Exception {
        if (gumdrop != null) {
            gumdrop.shutdown();
            gumdrop.join();
            gumdrop = null;
        }
    }

    /** Answers an upload with its size, anything else with SIZE bytes. */
    private static final class Transfer extends CollectingRequestHandler {
        private long received;
        private boolean upload;

        @Override
        public void headers(HttpResponse state, List<Header> headers) {
        }

        @Override
        public void startRequestBody(HttpResponse state) {
            upload = true;
        }

        @Override
        public void requestBodyContent(HttpResponse state, ByteBuffer data) {
            received += data.remaining();
            data.position(data.limit());
        }

        @Override
        public void requestComplete(HttpResponse state) {
            state.status(200);
            final HttpResponse response = state;
            final ByteBuffer body = upload
                    ? ByteBuffer.wrap(Long.toString(received).getBytes(StandardCharsets.US_ASCII))
                    : ByteBuffer.wrap(content());
            new Runnable() {
                @Override
                public void run() {
                    response.bodyContent(body);
                    if (body.hasRemaining()) {
                        response.onWritable(this);
                    } else {
                        response.endMessage();
                    }
                }
            }.run();
        }
    }

    private static byte[] content() {
        byte[] content = new byte[SIZE];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 251);
        }
        return content;
    }

    /** Checks the content as it arrives, pausing every megabyte if asked. */
    private static final class Reader extends DefaultHttpResponseHandler {
        final CountDownLatch done = new CountDownLatch(1);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        volatile Exception failure;
        HttpRequest pausing;
        private long nextPause = 1024 * 1024;
        private volatile boolean paused;
        int pauses;
        long whilePaused;

        @Override
        public void bodyContent(ByteBuffer data) {
            if (paused) {
                whilePaused += data.remaining();
            }
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            body.write(bytes, 0, bytes.length);
            if (pausing != null && !paused && body.size() >= nextPause) {
                nextPause += 1024 * 1024;
                paused = true;
                pauses++;
                pausing.pauseResponseBody();
                pausing.scheduleTimer(20L, new Runnable() {
                    @Override
                    public void run() {
                        paused = false;
                        pausing.resumeResponseBody();
                    }
                });
            }
        }

        @Override
        public void endMessage() {
            done.countDown();
        }

        @Override
        public void failed(Exception cause) {
            failure = cause;
            done.countDown();
        }

        void await() throws Exception {
            boolean finished = done.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue("stalled after " + body.size() + " bytes, " + pauses
                    + " pauses, paused " + paused, finished);
            assertNull(String.valueOf(failure), failure);
        }
    }

    @Test
    public void aLargeUploadArrivesWhole() throws Exception {
        HttpClient client = connect();
        try {
            Reader reader = new Reader();
            final HttpRequest request = client.request(HttpMethod.of("POST"), "/up", reader);
            final ByteBuffer data = ByteBuffer.wrap(content());
            new Runnable() {
                @Override
                public void run() {
                    request.bodyContent(data);
                    if (data.hasRemaining()) {
                        request.onWritable(this);
                    } else {
                        request.endMessage();
                    }
                }
            }.run();
            reader.await();
            assertEquals(Integer.toString(SIZE),
                    new String(reader.body.toByteArray(), StandardCharsets.US_ASCII));
        } finally {
            client.close();
        }
    }

    @Test
    public void aLargeResponseArrivesWhole() throws Exception {
        download(false);
    }

    @Test
    public void aResponsePausedOftenArrivesWhole() throws Exception {
        download(true);
    }

    private void download(boolean pause) throws Exception {
        HttpClient client = connect();
        try {
            Reader reader = new Reader();
            HttpRequest request = client.request(HttpMethod.of("GET"), "/down", reader);
            if (pause) {
                reader.pausing = request;
            }
            request.endMessage();
            reader.await();
            assertArrayEquals(content(), reader.body.toByteArray());
            if (pause) {
                assertTrue("paused " + reader.pauses, reader.pauses > 8);
                assertTrue("delivered while paused: " + reader.whilePaused,
                        reader.whilePaused < 4 * 1024 * 1024);
            }
        } finally {
            client.close();
        }
    }

    private HttpClient connect() throws Exception {
        HttpClient client = new HttpClient(TEST_HOST, H3_PORT);
        client.versions(HttpVersion.HTTP_3);
        client.tls(new TlsConfig().trustManager(TestTlsFiles.trustManager()).verifyPeer(true));
        client.altSvcEnabled(false);

        final CountDownLatch connected = new CountDownLatch(1);
        final AtomicReference<Exception> error = new AtomicReference<>();
        client.connect(gumdrop, new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                connected.countDown();
            }

            @Override
            public void onError(Exception cause) {
                error.set(cause);
                connected.countDown();
            }

            @Override
            public void onDisconnected() {
            }
        });

        assertTrue("HTTP/3 connection to " + TEST_HOST + ":" + H3_PORT + " timed out",
                connected.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNull("HTTP/3 connection failed: " + error.get(), error.get());
        return client;
    }
}
