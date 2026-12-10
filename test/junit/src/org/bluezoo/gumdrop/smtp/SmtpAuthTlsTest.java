/*
 * SmtpAuthTlsTest.java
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

package org.bluezoo.gumdrop.smtp;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.auth.SynchronousRealm;

import static org.junit.Assert.*;

/**
 * AUTH over a connection that is not yet encrypted, on a listener that
 * offers STARTTLS: a mechanism that sends a secret must wait for TLS, and a
 * client that is already part way through a transaction cannot change who it
 * is.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SmtpAuthTlsTest {

    private static final String USER = "alice@example.com";
    private static final String PASSWORD = "wonderland";

    /** A listener with TLS to offer. */
    private static final class TlsListener extends SmtpListener {
        @Override
        protected boolean isSTARTTLSAvailable() {
            return true;
        }
    }

    private SmtpListener listener;
    private SmtpProtocolHandler handler;
    private SMTPProtocolHandlerTest.StubEndpoint endpoint;

    @Before
    public void setUp() {
        listener = new TlsListener();
        listener.realm(new StubRealm());
        handler = new SmtpProtocolHandler(listener, null);
        endpoint = new SMTPProtocolHandlerTest.StubEndpoint();
        handler.connected(endpoint);
        endpoint.sentData.clear();
    }

    private void expect(String command, String code) {
        endpoint.sentData.clear();
        handler.receive(ByteBuffer.wrap(
                (command + "\r\n").getBytes(StandardCharsets.US_ASCII)));
        List<String> responses = endpoint.getResponses();
        assertFalse("No responses", responses.isEmpty());
        String response = responses.get(responses.size() - 1);
        assertTrue(command + " -> " + response, response.startsWith(code));
    }

    private static String plain(String user, String password) {
        return Base64.getEncoder().encodeToString(
                ("\0" + user + "\0" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void plainIsRefusedUntilTlsIsStarted() {
        expect("EHLO client.example.com", "250");
        expect("AUTH PLAIN " + plain(USER, PASSWORD), "538");
    }

    @Test
    public void loginIsRefusedUntilTlsIsStarted() {
        expect("EHLO client.example.com", "250");
        expect("AUTH LOGIN", "538");
    }

    @Test
    public void oauthBearerIsRefusedUntilTlsIsStarted() {
        expect("EHLO client.example.com", "250");
        expect("AUTH OAUTHBEARER " + Base64.getEncoder().encodeToString(
                "n,a=alice,\u0001auth=Bearer token\u0001\u0001".getBytes(StandardCharsets.UTF_8)),
                "538");
    }

    @Test
    public void scramNeedsNoTlsToKeepTheSecretOffTheWire() {
        expect("EHLO client.example.com", "250");
        // it gets as far as asking for the client's first message
        endpoint.sentData.clear();
        handler.receive(ByteBuffer.wrap("AUTH SCRAM-SHA-256\r\n".getBytes(StandardCharsets.US_ASCII)));
        String response = endpoint.getResponses().get(endpoint.getResponses().size() - 1);
        assertFalse(response, response.startsWith("538"));
    }

    @Test
    public void aClientInATransactionCannotAuthenticate() {
        endpoint.secure = true;
        expect("EHLO client.example.com", "250");
        expect("MAIL FROM:<mallory@example.org>", "250");
        expect("AUTH PLAIN " + plain(USER, PASSWORD), "503");
    }

    private static final class StubRealm implements SynchronousRealm {
        private final Set<SaslMechanism> supported = Collections.unmodifiableSet(
                EnumSet.of(SaslMechanism.PLAIN, SaslMechanism.LOGIN,
                        SaslMechanism.SCRAM_SHA_256, SaslMechanism.OAUTHBEARER));

        @Override
        public Set<SaslMechanism> getSupportedSASLMechanisms() {
            return supported;
        }

        @Override
        public boolean passwordMatch(String username, String password) {
            return USER.equals(username) && PASSWORD.equals(password);
        }

        @Override
        public String getDigestHA1(String username, String realmName) {
            return null;
        }

        @Override
        public boolean isUserInRole(String username, String role) {
            return false;
        }
    }
}
