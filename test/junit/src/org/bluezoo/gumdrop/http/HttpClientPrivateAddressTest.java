/*
 * HttpClientPrivateAddressTest.java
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

package org.bluezoo.gumdrop.http;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;

import static org.junit.Assert.assertTrue;

/**
 * A host given by name is checked once it has been resolved.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HttpClientPrivateAddressTest {

    @Test(timeout = 30000)
    public void aNameLeadingToAPrivateAddressIsNotConnectedTo() throws Exception {
        String[] hosts = { "localhost", "127.0.0.1" };
        Gumdrop gumdrop = Gumdrop.boot();
        ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        try {
            for (int i = 0; i < hosts.length; i++) {
                final CountDownLatch done = new CountDownLatch(1);
                final String[] outcome = new String[1];
                HttpClient client = new HttpClient(hosts[i], server.getLocalPort());
                client.blockPrivateAddresses(true);
                client.dnsHttpsRecordEnabled(false);
                client.connect(gumdrop, new HttpClientHandler() {
                    @Override
                    public void onConnected(Endpoint endpoint) {
                        outcome[0] = "connected";
                        done.countDown();
                    }

                    @Override
                    public void onSecurityEstablished(SecurityInfo info) {
                    }

                    @Override
                    public void onError(Exception cause) {
                        outcome[0] = String.valueOf(cause.getMessage());
                        done.countDown();
                    }

                    @Override
                    public void onDisconnected() {
                    }
                });
                assertTrue(done.await(10, TimeUnit.SECONDS));
                assertTrue(hosts[i] + ": " + outcome[0], outcome[0].contains("SSRF"));
            }
        } finally {
            server.close();
            gumdrop.shutdownNow();
        }
    }
}
