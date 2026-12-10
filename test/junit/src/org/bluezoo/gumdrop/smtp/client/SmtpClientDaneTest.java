/*
 * SmtpClientDaneTest.java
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

package org.bluezoo.gumdrop.smtp.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsQuestion;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnssecStatus;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.dns.client.DnssecAwareQueryCallback;

import static org.junit.Assert.assertEquals;

/**
 * A TLSA lookup that cannot be trusted must not be taken to mean that there
 * are no TLSA records (RFC 7672 section 2.1).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SmtpClientDaneTest {

    private final List<Exception> errors = new ArrayList<Exception>();

    private void connect(DnsResolver resolver) {
        SmtpClient client = new SmtpClient("mx.example.com", 25);
        client.daneResolver(resolver);
        client.connect(null, new RemoteGreeting() {
            @Override
            public void onConnected(Endpoint endpoint) {
            }

            @Override
            public void onDisconnected() {
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
            }

            @Override
            public void onError(Exception cause) {
                errors.add(cause);
            }

            @Override
            public void handleGreeting(ClientHelloState hello, String message, boolean esmtp) {
            }

            @Override
            public void handleServiceUnavailable(String message) {
            }
        });
    }

    private static DnsResolver answering(final DnssecStatus status, final int rcode) {
        return new DnsResolver() {
            @Override
            public void queryTLSA(String name, DnsQueryCallback callback) {
                DnsMessage response = new DnsMessage(1, DnsMessage.FLAG_QR | rcode,
                        Collections.<DnsQuestion>emptyList(),
                        Collections.<DnsResourceRecord>emptyList(),
                        Collections.<DnsResourceRecord>emptyList(),
                        Collections.<DnsResourceRecord>emptyList());
                ((DnssecAwareQueryCallback) callback).onResponse(response, status);
            }
        };
    }

    @Test
    public void aBogusAnswerStopsTheConnection() {
        connect(answering(DnssecStatus.BOGUS, DnsMessage.RCODE_NOERROR));
        assertEquals(1, errors.size());
    }

    @Test
    public void aFailedLookupStopsTheConnection() {
        connect(answering(DnssecStatus.INDETERMINATE, DnsMessage.RCODE_SERVFAIL));
        assertEquals(1, errors.size());
        connect(new DnsResolver() {
            @Override
            public void queryTLSA(String name, DnsQueryCallback callback) {
                callback.onError("timeout");
            }
        });
        assertEquals(2, errors.size());
    }
}
