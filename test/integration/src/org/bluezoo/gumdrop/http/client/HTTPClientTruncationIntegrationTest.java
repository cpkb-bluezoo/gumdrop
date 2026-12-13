/*
 * HTTPClientTruncationIntegrationTest.java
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

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.GumdropConfig;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TestTlsFiles;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What the client makes of a response over TLS whose connection ends with or
 * without {@code close_notify}. The server is the JDK's TLS, so that it can
 * stop without saying so.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HTTPClientTruncationIntegrationTest {

    private static final String TEST_HOST = "::1";

    // no length and not chunked: the response runs until the connection ends
    private static final String UNTIL_CLOSE =
            "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\npart of a page";
    private static final String COUNTED =
            "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 4\r\n\r\nall.";

    private Gumdrop gumdrop;

    @BeforeClass
    public static void requireTlsFixtures() {
        TestTlsFiles.assumeAvailable();
    }

    @Before
    public void setUp() throws Exception {
        gumdrop = Gumdrop.boot(GumdropConfig.create().workerThreads(1).drainTimeoutMs(0));
    }

    @After
    public void tearDown() {
        if (gumdrop != null) {
            gumdrop.shutdown();
        }
    }

    @Test
    public void aResponseCutOffWithoutCloseNotifyFails() throws Exception {
        assertEquals("failed", fetch(UNTIL_CLOSE, false));
    }

    @Test
    public void aResponseEndedWithCloseNotifyCompletes() throws Exception {
        assertEquals("complete", fetch(UNTIL_CLOSE, true));
    }

    /** Its length says when this one is whole, however the connection ends. */
    @Test
    public void aCountedResponseNeedsNoCloseNotify() throws Exception {
        assertEquals("complete", fetch(COUNTED, false));
    }

    private String fetch(String response, boolean closeNotify) throws Exception {
        final ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName(TEST_HOST));
        listener.setSoTimeout(10000);
        Thread server = serve(listener, response, closeNotify);
        try {
            TcpTransportFactory factory = new TcpTransportFactory();
            factory.setSecure(true);
            factory.setApplicationProtocols("http/1.1");
            factory.setTrustManager(TestTlsFiles.trustManager());
            factory.start();
            final CountDownLatch connected = new CountDownLatch(1);
            HttpClientProtocolHandler protocol = new HttpClientProtocolHandler(
                    new HttpClientHandler() {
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
                    }, TEST_HOST, listener.getLocalPort(), true);
            ClientEndpoint client = new ClientEndpoint(factory, gumdrop.nextWorkerLoop(),
                    TEST_HOST, listener.getLocalPort());
            client.connect(gumdrop, protocol);
            assertTrue(connected.await(10, TimeUnit.SECONDS));

            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<String> outcome = new AtomicReference<String>();
            HttpRequest request = protocol.get("/", new DefaultHttpResponseHandler() {
                @Override
                public void endMessage() {
                    outcome.compareAndSet(null, "complete");
                    done.countDown();
                }

                @Override
                public void failed(Exception cause) {
                    outcome.compareAndSet(null, "failed");
                    done.countDown();
                }
            });
            request.endMessage();
            assertTrue(done.await(10, TimeUnit.SECONDS));
            protocol.close();
            return outcome.get();
        } finally {
            listener.close();
            server.join(10000);
        }
    }

    private Thread serve(final ServerSocket listener, final String response,
            final boolean closeNotify) throws Exception {
        List<X509Certificate> chain = TestTlsFiles.certificateChain();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", TestTlsFiles.privateKey(), new char[0],
                chain.toArray(new X509Certificate[chain.size()]));
        KeyManagerFactory managers = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, new char[0]);
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        Thread thread = new Thread() {
            @Override
            public void run() {
                try (Socket plain = listener.accept()) {
                    plain.setSoTimeout(10000);
                    SSLSocket secured = (SSLSocket) context.getSocketFactory()
                            .createSocket(plain, null, plain.getPort(), false);
                    secured.setUseClientMode(false);
                    readRequest(secured.getInputStream());
                    secured.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    secured.getOutputStream().flush();
                    if (closeNotify) {
                        secured.shutdownOutput();
                    } else {
                        plain.shutdownOutput();
                    }
                    // hold the socket until the client has finished with it
                    while (plain.getInputStream().read() >= 0) {
                        continue;
                    }
                } catch (IOException e) {
                    Logger.getLogger(HTTPClientTruncationIntegrationTest.class.getName())
                            .log(Level.FINE, "scripted server ended", e);
                }
            }
        };
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    // to the blank line that ends the header section
    private static void readRequest(InputStream in) throws IOException {
        int newlines = 0;
        for (int c = in.read(); c >= 0; c = in.read()) {
            if (c == '\n') {
                if (++newlines == 2) {
                    return;
                }
            } else if (c != '\r') {
                newlines = 0;
            }
        }
    }
}
