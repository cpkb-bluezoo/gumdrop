/*
 * SocksTunnelTlsIntegrationTest.java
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

package org.bluezoo.gumdrop.socks.client;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TestCertificateManager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * TLS started through a SOCKS tunnel authenticates the destination, not the
 * proxy. The proxy here plays the destination too, holding a certificate for
 * its own name, as a hostile proxy would.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SocksTunnelTlsIntegrationTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** Grants the CONNECT, then answers TLS with a certificate for localhost. */
    private static final class Proxy extends Thread {
        final ServerSocket server;
        private final SSLContext tls;

        Proxy(SSLContext tls) throws IOException {
            this.tls = tls;
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                Socket s = server.accept();
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                read(in, 3);                        // greeting
                out.write(new byte[] {5, 0});
                byte[] head = read(in, 5);          // request up to the name length
                read(in, (head[4] & 0xff) + 2);
                out.write(new byte[] {5, 0, 0, 1, 127, 0, 0, 1, 0, 80});
                SSLSocket secured = (SSLSocket) tls.getSocketFactory()
                        .createSocket(s, "localhost", s.getPort(), true);
                secured.setUseClientMode(false);
                secured.startHandshake();
                secured.getInputStream().read();
            } catch (IOException e) {
                // the client is expected to abandon the handshake
            }
        }

        private static byte[] read(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            for (int i = 0; i < n; ) {
                int r = in.read(b, i, n - i);
                if (r < 0) {
                    throw new IOException("closed");
                }
                i += r;
            }
            return b;
        }
    }

    /** Starts TLS as soon as the tunnel is open. */
    private static final class Inner implements ProtocolHandler {
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean secured;

        @Override
        public void connected(Endpoint endpoint) {
            try {
                endpoint.startTLS();
            } catch (IOException e) {
                error(e);
            }
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
            secured = true;
            done.countDown();
        }

        @Override
        public void receive(ByteBuffer data) {
        }

        @Override
        public void disconnected() {
            done.countDown();
        }

        @Override
        public void error(Exception cause) {
            done.countDown();
        }
    }

    private boolean tlsSucceedsFor(String destination) throws Exception {
        TestCertificateManager certs = new TestCertificateManager(folder.newFolder());
        certs.generateCA("Test CA", 1);
        certs.generateServerCertificate("localhost", 1);
        File keystore = folder.newFile();
        certs.saveServerKeystore(keystore, "secret");
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystore)) {
            ks.load(in, "secret".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "secret".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(kmf.getKeyManagers(), null, null);

        Proxy proxy = new Proxy(tls);
        proxy.start();
        TcpTransportFactory factory = new TcpTransportFactory();
        factory.setTrustManager(certs.createClientTrustManager());
        factory.start();
        Gumdrop gumdrop = Gumdrop.boot();
        ClientEndpoint client = new ClientEndpoint(factory, "localhost", proxy.server.getLocalPort());
        Inner inner = new Inner();
        try {
            client.connect(gumdrop, new SocksClientHandler(destination, 443,
                    new SocksClientConfig(), inner));
            assertTrue(inner.done.await(20, TimeUnit.SECONDS));
            return inner.secured;
        } finally {
            client.close();
            proxy.server.close();
            gumdrop.shutdown();
        }
    }

    @Test(timeout = 60000)
    public void theProxysCertificateDoesNotPassForTheDestination() throws Exception {
        assertEquals(false, tlsSucceedsFor("destination.example"));
    }

    @Test(timeout = 60000)
    public void theDestinationsCertificateIsAccepted() throws Exception {
        assertEquals(true, tlsSucceedsFor("localhost"));
    }
}
