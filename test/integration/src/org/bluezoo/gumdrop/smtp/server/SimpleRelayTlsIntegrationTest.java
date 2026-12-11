/*
 * SimpleRelayTlsIntegrationTest.java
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

package org.bluezoo.gumdrop.smtp.server;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TestCertificateManager;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.smtp.SmtpListener;
import org.bluezoo.gumdrop.smtp.client.*;
import org.bluezoo.gumdrop.tls.TlsConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The relay's two kinds of {@code STARTTLS}, against a server whose
 * certificate is neither trusted nor for the right name.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SimpleRelayTlsIntegrationTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test(timeout = 30000)
    public void onlyAnAuthenticatedUpgradeChecksTheCertificate() throws Exception {
        File dir = folder.getRoot();
        TestCertificateManager certs = new TestCertificateManager(dir);
        certs.generateCA("Test CA", 365);
        certs.generateServerCertificate("localhost", 365);
        File keystore = new File(dir, "relay-test-keystore.p12");
        certs.saveServerKeystore(keystore, "testpass");

        int port;
        ServerSocket probe = new ServerSocket(0);
        port = probe.getLocalPort();
        probe.close();

        Gumdrop gumdrop = Gumdrop.boot();
        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            gumdrop.addServer(SmtpServer.compose()
                    .listener(new SmtpListener().port(port).addresses(loopback)
                            .tls(TlsConfig.keystore(keystore.toPath(), "testpass")))
                    .sessionPerConnection(new Supplier<ClientConnected>() {
                        @Override
                        public ClientConnected get() {
                            return new Greeter();
                        }
                    })
                    .server());
            DnsResolver resolver = new DnsResolver().selectorLoop(gumdrop.nextWorkerLoop());
            SimpleRelayHandler relay = new SimpleRelayHandler(resolver, "relay.example.com", port);

            assertEquals("secured", upgrade(relay, loopback, false));
            assertEquals("refused", upgrade(relay, loopback, true));
        } finally {
            gumdrop.shutdownNow();
        }
    }

    private String upgrade(SimpleRelayHandler relay, InetAddress address, boolean authenticate)
            throws Exception {
        Upgrade upgrade = new Upgrade();
        relay.connectDelivery("mx.mismatch.example", address,
                new SmtpClientProtocolHandler(upgrade), authenticate);
        assertTrue(upgrade.done.await(10, TimeUnit.SECONDS));
        return upgrade.outcome;
    }

    private static final class Greeter implements ClientConnected {
        @Override
        public void connected(ConnectedState state, Endpoint endpoint) {
            state.acceptConnection("mx ESMTP", null);
        }

        @Override
        public void disconnected() {
        }
    }

    private static final class Upgrade
            implements RemoteGreeting, EhloReplyHandler, StarttlsReplyHandler {

        final CountDownLatch done = new CountDownLatch(1);
        volatile String outcome;

        private void end(String result) {
            if (outcome == null) {
                outcome = result;
                done.countDown();
            }
        }

        @Override
        public void handleGreeting(ClientHelloState hello, String message, boolean esmtp) {
            hello.ehlo("relay.example.com", this);
        }

        @Override
        public void handleEhlo(ClientSession session, boolean starttls, long maxSize,
                List<String> authMethods, boolean pipelining) {
            if (starttls) {
                session.starttls(this);
            } else {
                end("not offered");
            }
        }

        @Override
        public void handleTlsEstablished(ClientPostTls postTls) {
            end("secured");
        }

        @Override
        public void handleTlsUnavailable(ClientSession session) {
            end("refused");
        }

        @Override
        public void handlePermanentFailure(String message) {
            end("refused");
        }

        @Override
        public void handleEhloNotSupported(ClientHelloState hello) {
            end("no esmtp");
        }

        @Override
        public void handleServiceUnavailable(String message) {
            end("unavailable");
        }

        @Override
        public void handleServiceClosing(String message) {
            end("closing");
        }

        @Override
        public void onConnected(Endpoint endpoint) {
        }

        @Override
        public void onSecurityEstablished(SecurityInfo info) {
        }

        @Override
        public void onError(Exception cause) {
            end("refused");
        }

        @Override
        public void onDisconnected() {
            end("refused");
        }
    }
}
