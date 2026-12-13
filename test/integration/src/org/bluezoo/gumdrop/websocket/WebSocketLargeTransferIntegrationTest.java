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

package org.bluezoo.gumdrop.websocket;

import java.nio.file.Path;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.TestTlsFiles;
import org.bluezoo.gumdrop.http.h3.Http3Listener;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.Random;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.bluezoo.gumdrop.AbstractServerIntegrationTest;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.http.HttpServer;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.websocket.client.WebSocketClient;
import org.bluezoo.gumdrop.websocket.server.WebSocketRequestHandler;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WebSocket messages over a real connection, far more in total than either
 * end holds, and one very large one, each sent as there is room, in each
 * direction.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class WebSocketLargeTransferIntegrationTest extends AbstractServerIntegrationTest {

    private static final int PORT = 18098;
    private static final int H3_PORT = 18100;
    private static final int MANY = 256;
    private static final int SMALL = 64 * 1024;
    private static final int LARGE = 16 * 1024 * 1024;

    private static final Timer timer = new Timer(true);

    private static byte[] content(int index, int size) {
        byte[] data = new byte[size];
        new Random(index).nextBytes(data);
        return data;
    }

    /** Sends the messages, one each time the session has room. */
    private static void sendAll(final WebSocketSession session, final int count,
            final int size, final AtomicReference<String> failure) {
        new Runnable() {
            private int sent;

            @Override
            public void run() {
                try {
                    while (sent < count && session.isReady()) {
                        session.sendBinary(ByteBuffer.wrap(content(sent, size)));
                        sent++;
                    }
                    if (sent < count) {
                        session.onReady(this);
                    }
                } catch (IOException e) {
                    failure.compareAndSet(null, e.toString());
                }
            }
        }.run();
    }

    /** Checks messages as they arrive, and says when all have. */
    private abstract static class Checker implements WebSocketEventHandler {
        final AtomicReference<String> failure = new AtomicReference<String>();
        volatile int received;
        int expected;
        int size;
        // pause after every this many messages, 0 for never
        int pauseEvery;
        private volatile boolean paused;
        volatile int whilePaused;

        private void pauseBriefly(final WebSocketSession session) {
            paused = true;
            session.pauseMessages();
            timer.schedule(new TimerTask() {
                @Override
                public void run() {
                    paused = false;
                    session.resumeMessages();
                }
            }, 20L);
        }

        @Override
        public void opened(WebSocketSession session) {
        }

        @Override
        public void textMessageReceived(WebSocketSession session, String message) {
        }

        @Override
        public void binaryMessageReceived(WebSocketSession session, ByteBuffer data) {
            if (!data.equals(ByteBuffer.wrap(content(received, size)))) {
                failure.compareAndSet(null, "message " + received + " differs");
            }
            received++;
            if (paused) {
                whilePaused++;
            }
            if (received == expected) {
                all(session);
            } else if (pauseEvery > 0 && !paused && received % pauseEvery == 0) {
                pauseBriefly(session);
            }
        }

        abstract void all(WebSocketSession session);

        @Override
        public void closed(int code, String reason) {
        }

        @Override
        public void error(Throwable cause) {
            failure.compareAndSet(null, cause.toString());
        }
    }

    // "up <count> <size>" says what is coming; "down <count> <size>" asks for it
    private static final class Peer extends Checker {
        @Override
        public void textMessageReceived(WebSocketSession session, String message) {
            String[] words = new String[3];
            int first = message.indexOf(' ');
            int second = message.indexOf(' ', first + 1);
            words[0] = message.substring(0, first);
            words[1] = message.substring(first + 1, second);
            words[2] = message.substring(second + 1);
            if (words[0].startsWith("up")) {
                // "up-paused" asks this end to pause as it reads
                pauseEvery = words[0].endsWith("paused") ? 16 : 0;
                expected = Integer.parseInt(words[1]);
                size = Integer.parseInt(words[2]);
                received = 0;
            } else {
                sendAll(session, Integer.parseInt(words[1]), Integer.parseInt(words[2]), failure);
            }
        }

        @Override
        void all(WebSocketSession session) {
            try {
                String result = failure.get();
                if (result == null && whilePaused > MANY / 4) {
                    result = whilePaused + " messages delivered while paused";
                }
                session.sendText(result == null ? "ok" : result);
            } catch (IOException e) {
                failure.compareAndSet(null, e.toString());
            }
        }
    }

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        return Collections.singletonList(HttpServer.compose()
                .listener(new Http2Listener()
                        .port(PORT)
                        .addresses(InetAddress.getByName("::1")))
                .listener(http3())
                .streamHandler(WebSocketRequestHandler.builder()
                        .onConnect(new WebSocketRequestHandler.ConnectionHandlerFactory() {
                            @Override
                            public WebSocketEventHandler create(String path,
                                    WebSocketRequestHandler.UpgradeRequest request) {
                                return new Peer();
                            }
                        })
                        .build())
                .server());
    }

    private static Http3Listener http3() throws Exception {
        TestTlsFiles.assumeAvailable();
        Http3Listener listener = new Http3Listener();
        listener.port(H3_PORT);
        listener.addresses(InetAddress.getByName("::1"));
        listener.tls(TlsConfig.pem(Path.of(TestTlsFiles.certFile().toString()),
                Path.of(TestTlsFiles.keyFile().toString())));
        return listener;
    }

    @Test
    public void manyMessagesUpOverHttp3() throws Exception {
        up(3, MANY, SMALL);
    }

    @Test
    public void manyMessagesDownOverHttp3() throws Exception {
        down(3, MANY, SMALL);
    }

    @Test
    public void aLargeMessageUpOverHttp3() throws Exception {
        up(3, 1, LARGE);
    }

    @Test
    public void aLargeMessageDownOverHttp3() throws Exception {
        down(3, 1, LARGE);
    }

    @Test
    public void aPausedServerGetsAllOverEachVersion() throws Exception {
        for (int version = 1; version <= 3; version++) {
            upload("up-paused", version, MANY, SMALL);
        }
    }

    @Test
    public void aPausedClientGetsAllOverEachVersion() throws Exception {
        for (int version = 1; version <= 3; version++) {
            download(version, MANY, SMALL, 16);
        }
    }

    @Test
    public void manyMessagesUpOverHttp1() throws Exception {
        up(1, MANY, SMALL);
    }

    @Test
    public void manyMessagesDownOverHttp1() throws Exception {
        down(1, MANY, SMALL);
    }

    @Test
    public void aLargeMessageUpOverHttp1() throws Exception {
        up(1, 1, LARGE);
    }

    @Test
    public void aLargeMessageDownOverHttp1() throws Exception {
        down(1, 1, LARGE);
    }

    @Test
    public void manyMessagesUpOverHttp2() throws Exception {
        up(2, MANY, SMALL);
    }

    @Test
    public void manyMessagesDownOverHttp2() throws Exception {
        down(2, MANY, SMALL);
    }

    @Test
    public void aLargeMessageUpOverHttp2() throws Exception {
        up(2, 1, LARGE);
    }

    @Test
    public void aLargeMessageDownOverHttp2() throws Exception {
        down(2, 1, LARGE);
    }

    private void up(int version, int count, int bytes) throws Exception {
        upload("up", version, count, bytes);
    }

    private void upload(final String verb, int version, final int count, final int bytes)
            throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> answer = new AtomicReference<String>();
        final Checker client = new Checker() {
            @Override
            public void opened(WebSocketSession session) {
                try {
                    session.sendText(verb + " " + count + " " + bytes);
                } catch (IOException e) {
                    failure.compareAndSet(null, e.toString());
                }
                // the first message may have to wait for this one
                sendAll(session, count, bytes, failure);
            }

            @Override
            public void textMessageReceived(WebSocketSession session, String message) {
                answer.set(message);
                done.countDown();
            }

            @Override
            void all(WebSocketSession session) {
            }
        };
        run(version, client, done);
        assertEquals("ok", answer.get());
    }

    private void down(int version, int count, int bytes) throws Exception {
        download(version, count, bytes, 0);
    }

    private void download(int version, final int count, final int bytes, int pauseEvery)
            throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final Checker client = new Checker() {
            @Override
            public void opened(WebSocketSession session) {
                try {
                    session.sendText("down " + count + " " + bytes);
                } catch (IOException e) {
                    failure.compareAndSet(null, e.toString());
                }
            }

            @Override
            void all(WebSocketSession session) {
                done.countDown();
            }
        };
        client.expected = count;
        client.size = bytes;
        client.pauseEvery = pauseEvery;
        run(version, client, done);
        assertEquals(count, client.received);
        assertTrue(client.whilePaused + " messages delivered while paused",
                client.whilePaused <= count / 4);
    }

    private void run(int version, Checker handler, CountDownLatch done) throws Exception {
        WebSocketClient client = new WebSocketClient("::1", version == 3 ? H3_PORT : PORT);
        if (version == 3) {
            client.versions(HttpVersion.HTTP_3);
            // the test certificate is its own
            client.tls(new TlsConfig().verifyPeer(false));
        } else if (version == 2) {
            client.versions(HttpVersion.HTTP_2_0);
            client.h2WithPriorKnowledge(true);
        } else {
            client.versions(HttpVersion.HTTP_1_1);
        }
        client.dnsHttpsRecordEnabled(false);
        client.connect(gumdrop, "/large", handler);
        try {
            boolean finished = done.await(20, TimeUnit.SECONDS);
            assertTrue("stalled after " + handler.received + " messages: "
                    + handler.failure.get(), finished);
            assertNull(handler.failure.get(), handler.failure.get());
        } finally {
            client.close();
        }
    }
}
