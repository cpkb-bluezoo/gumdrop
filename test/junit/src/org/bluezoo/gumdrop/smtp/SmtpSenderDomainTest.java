/*
 * SmtpSenderDomainTest.java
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
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.auth.SynchronousRealm;

import static org.junit.Assert.*;

/**
 * Which addresses an authenticated user may put in MAIL FROM: its own name,
 * its name at one of the listener's sender domains, or whatever the realm
 * lets it act as.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SmtpSenderDomainTest {

    private SmtpListener listener;
    private SmtpProtocolHandler handler;
    private SMTPProtocolHandlerTest.StubEndpoint endpoint;

    @Before
    public void setUp() {
        listener = new SmtpListener();
        listener.realm(new StubRealm());
    }

    private void logIn(String user) {
        handler = new SmtpProtocolHandler(listener, null);
        endpoint = new SMTPProtocolHandlerTest.StubEndpoint();
        endpoint.secure = true;
        handler.connected(endpoint);
        expect("EHLO client.example.com", "250");
        expect("AUTH PLAIN " + Base64.getEncoder().encodeToString(
                ("\0" + user + "\0pw").getBytes(StandardCharsets.UTF_8)), "235");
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

    @Test
    public void aUserNameIsNotAUserAtAnyDomain() {
        logIn("alice");
        expect("MAIL FROM:<alice@victim.example>", "5");
    }

    @Test
    public void aUserNameAtASenderDomainIsTheUser() {
        listener.senderDomains(Arrays.asList("example.org", "Example.NET"));
        logIn("alice");
        expect("MAIL FROM:<Alice@EXAMPLE.org>", "250");
        expect("RSET", "250");
        expect("MAIL FROM:<alice@example.net>", "250");
        expect("RSET", "250");
        expect("MAIL FROM:<alice@sub.example.org>", "5");
        expect("MAIL FROM:<bob@example.org>", "5");
    }

    @Test
    public void aFullAddressAsUserNameMaySendAsItself() {
        logIn("carol@example.org");
        expect("MAIL FROM:<carol@example.org>", "250");
    }

    @Test
    public void theRealmMayAllowOtherAddresses() {
        logIn("alice");
        expect("MAIL FROM:<sales@example.org>", "250");
    }

    private static final class StubRealm implements SynchronousRealm {
        @Override
        public Set<SaslMechanism> getSupportedSASLMechanisms() {
            return Collections.unmodifiableSet(EnumSet.of(SaslMechanism.PLAIN));
        }

        @Override
        public boolean passwordMatch(String username, String password) {
            return "pw".equals(password);
        }

        @Override
        public void authorizeAs(String authenticatedUser, String requestedUser,
                                RealmCallback<Boolean> callback) {
            // alice also answers for the sales alias
            callback.completed(Boolean.valueOf("alice".equals(authenticatedUser)
                    && "sales@example.org".equals(requestedUser)));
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
