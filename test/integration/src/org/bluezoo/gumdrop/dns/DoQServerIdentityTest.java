/*
 * DoQServerIdentityTest.java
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

package org.bluezoo.gumdrop.dns;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.IntegrationLoop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.dns.client.DnsClientTransportHandler;
import org.bluezoo.gumdrop.dns.client.DoQClientTransport;
import org.bluezoo.gumdrop.dns.server.DnsServer;
import org.bluezoo.gumdrop.quic.QuicEngine;
import org.bluezoo.gumdrop.quic.QuicTransportFactory;

/**
 * A DoQ client must check that the certificate it is shown, trusted or not,
 * belongs to the server it asked for (RFC 9250 section 5.1).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DoQServerIdentityTest {

    @Test
    public void aCertificateForTheServerAddressIsAccepted() throws Exception {
        assertTrue(connects("ip:127.0.0.1"));
    }

    @Test
    public void aTrustedCertificateForAnotherAddressIsRefused() throws Exception {
        assertFalse(connects("ip:192.0.2.1"));
    }

    // Whether a client that trusts the server's certificate, which carries
    // the given name, gets as far as a usable connection to 127.0.0.1
    private boolean connects(String san) throws Exception {
        Path directory = Files.createTempDirectory("doq-identity-test");
        Path keystore = directory.resolve("server.p12");
        Path certFile = directory.resolve("cert.pem");
        Path keyFile = directory.resolve("key.pem");
        SelectorLoop loop = new SelectorLoop(0);
        QuicEngine serverEngine = null;
        DoQClientTransport transport = new DoQClientTransport();
        try {
            run("keytool", "-genkeypair", "-alias", "server", "-keyalg", "EC",
                    "-groupname", "secp256r1", "-validity", "1", "-dname", "CN=doq",
                    "-ext", "SAN=" + san, "-keystore", keystore.toString(),
                    "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit");
            run("openssl", "pkcs12", "-in", keystore.toString(), "-nodes", "-nocerts",
                    "-out", keyFile.toString(), "-passin", "pass:changeit");
            run("openssl", "pkcs12", "-in", keystore.toString(), "-nokeys",
                    "-out", certFile.toString(), "-passin", "pass:changeit");

            loop.start();
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols("doq");
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();
            final DnsServer dnsService = new DnsServer();
            InetAddress address = InetAddress.getByName("127.0.0.1");
            serverEngine = serverFactory.createServerEngine(address, 0, new StreamAcceptHandler() {
                @Override
                public ProtocolHandler acceptStream(Endpoint stream) {
                    return new DoQStreamHandler(dnsService);
                }
            }, loop);
            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            final CountDownLatch connected = new CountDownLatch(1);
            DoQClientTransport.connectedObserver = new Runnable() {
                @Override
                public void run() {
                    connected.countDown();
                }
            };
            transport.caFile(certFile);
            transport.open(address, port, loop, new DnsClientTransportHandler() {
                @Override
                public void onReceive(ByteBuffer data) {
                }

                @Override
                public void onError(Exception cause) {
                }
            });
            return connected.await(5, TimeUnit.SECONDS);
        } finally {
            DoQClientTransport.connectedObserver = null;
            transport.close();
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
            loop.shutdown();
            loop.awaitQuiesce(2000);
            File[] files = directory.toFile().listFiles();
            for (int i = 0; files != null && i < files.length; i++) {
                Files.delete(files[i].toPath());
            }
            Files.delete(directory);
        }
    }

    private static void run(String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            fail(command[0] + " failed");
        }
    }

}
