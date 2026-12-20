/*
 * SmtpSessionEdgesTest.java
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

import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import java.security.Principal;
import java.util.EnumSet;
import java.util.Set;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.SynchronousRealm;
import org.bluezoo.gumdrop.smtp.server.ResetState;
import org.bluezoo.gumdrop.smtp.SmtpPipeline;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.smtp.server.RecipientHandler;
import org.bluezoo.gumdrop.smtp.server.RecipientState;
import org.bluezoo.gumdrop.smtp.server.MessageStartState;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;
import org.bluezoo.gumdrop.smtp.server.ClientConnected;
import org.bluezoo.gumdrop.smtp.server.ConnectedState;
import org.bluezoo.gumdrop.smtp.server.HelloHandler;
import org.bluezoo.gumdrop.smtp.server.HelloState;
import org.bluezoo.gumdrop.smtp.server.MailFromHandler;
import org.bluezoo.gumdrop.smtp.server.MailFromState;
import org.bluezoo.gumdrop.smtp.server.AuthenticateState;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Input that arrives where the session should not take it as a command:
 * after the connection is closing, ahead of a pending decision, or as the
 * content of a refused BDAT chunk.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SmtpSessionEdgesTest {

    private SmtpListener listener;
    private SmtpProtocolHandler handler;
    private RecordingStubEndpoint endpoint;

    @Before
    public void setUp() {
        listener = new SmtpListener();
        endpoint = new RecordingStubEndpoint(25);
    }

    private void connect(ClientConnected session) {
        handler = new SmtpProtocolHandler(listener, session);
        handler.connected(endpoint);
        endpoint.clearResponses();
    }

    private void raw(String text) {
        handler.receive(ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII)));
    }

    private String codes() {
        StringBuilder sb = new StringBuilder();
        List<String> lines = endpoint.getResponses();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                sb.append(line, 0, 3).append(' ');
            }
        }
        return sb.toString().trim();
    }

    @Test
    public void nothingIsProcessedAfterQuit() {
        connect(null);
        raw("EHLO c.example.com\r\nQUIT\r\nMAIL FROM:<a@example.com>\r\n");
        raw("NOOP\r\n");
        assertEquals("250 221", codes());
    }

    @Test
    public void theSessionHandlerHearsOfTheDisconnectionOnce() {
        Session session = new Session();
        connect(session);
        raw("QUIT\r\n");
        handler.disconnected();
        assertEquals(1, session.disconnections);
    }

    @Test
    public void pipelinedCommandsWaitForAnUndecidedSender() {
        Session session = new Session();
        connect(session);
        raw("EHLO c.example.com\r\n");
        endpoint.clearResponses();
        raw("MAIL FROM:<a@example.com>\r\nMAIL FROM:<b@example.com>\r\nNOOP\r\n");
        assertEquals("", codes());
        assertEquals(1, session.senders.size());
        session.pending.acceptSender(null);
        assertEquals("250 503 250", codes());
    }

    @Test
    public void theContentOfARefusedChunkIsNotReadAsCommands() {
        connect(null);
        raw("EHLO c.example.com\r\n");
        endpoint.clearResponses();
        // no transaction, so refused; the 6 octets are content all the same
        raw("BDAT 6\r\nQUIT\r\nNOOP\r\n");
        assertEquals("503 250", codes());
        endpoint.clearResponses();
        raw("BDAT 6 NONSENSE\r\nQU");
        raw("IT\r\nNOOP\r\n");
        assertEquals("503 250", codes());
    }

    @Test
    public void aBdatOfUnknownLengthClosesTheConnection() {
        connect(null);
        raw("EHLO c.example.com\r\n");
        endpoint.clearResponses();
        raw("BDAT x\r\nNOOP\r\n");
        assertEquals("501", codes());
        assertTrue(!endpoint.isOpen());
    }

    @Test
    public void aRefusedTokenCountsAsAFailureAndCannotBeRetried() {
        TokenRealm realm = new TokenRealm();
        Counting counting = new Counting();
        counting.realm(realm);
        listener = counting;
        endpoint.setSecure(true);
        handler = new SmtpProtocolHandler(listener, null);
        handler.connected(endpoint);
        handler.securityEstablished(null);
        raw("EHLO c.example.com\r\n");
        endpoint.clearResponses();
        String token = Base64.getEncoder().encodeToString(
                "n,,\u0001auth=Bearer bad\u0001\u0001".getBytes(StandardCharsets.US_ASCII));
        raw("AUTH OAUTHBEARER " + token + "\r\n");
        assertEquals("334", codes());
        assertEquals("counted at once", 1, counting.failures);
        raw(token + "\r\n");
        assertEquals("334 535", codes());
        assertEquals("one token per exchange", 1, realm.calls);
        assertEquals(1, counting.failures);
    }

    @Test
    public void anUnknownScramUserIsChallengedLikeAnyOther() {
        listener.realm(new TokenRealm());
        endpoint.setSecure(true);
        handler = new SmtpProtocolHandler(listener, null);
        handler.connected(endpoint);
        handler.securityEstablished(null);
        raw("EHLO c.example.com\r\n");
        String first = Base64.getEncoder().encodeToString(
                "n,,n=ghost,r=abcdef".getBytes(StandardCharsets.US_ASCII));
        String salt = null;
        for (int i = 0; i < 2; i++) {
            endpoint.clearResponses();
            raw("AUTH SCRAM-SHA-256 " + first + "\r\n");
            assertEquals("334", codes());
            String challenge = new String(Base64.getDecoder().decode(
                    endpoint.getResponses().get(0).substring(4).trim()),
                    StandardCharsets.US_ASCII);
            String seen = challenge.substring(challenge.indexOf(",s="));
            assertTrue(salt == null || salt.equals(seen));
            salt = seen;
            endpoint.clearResponses();
            raw(Base64.getEncoder().encodeToString("c=biws,r=x,p=AAAA"
                    .getBytes(StandardCharsets.US_ASCII)) + "\r\n");
            assertEquals("535", codes());
        }
    }

    @Test
    public void aMessageRefusedAtItsFirstChunkIsAnsweredOnce() {
        Session session = new Session();
        session.refuseMessage = true;
        connect(session);
        raw("EHLO c.example.com\r\n");
        raw("MAIL FROM:<a@example.com>\r\n");
        session.pending.acceptSender(session);
        raw("RCPT TO:<b@example.com>\r\n");
        endpoint.clearResponses();
        raw("BDAT 6 LAST\r\n");
        assertEquals("not before the chunk has arrived", "", codes());
        raw("QUIT\r\nNOOP\r\n");
        assertEquals("452 250", codes());
    }

    @Test
    public void theHandlerForTheCurrentStageHearsOfQuit() {
        String[] steps = { "EHLO c.example.com", "MAIL FROM:<a@example.com>" };
        for (int stage = 0; stage <= steps.length; stage++) {
            setUp();
            Session session = new Session();
            connect(session);
            for (int i = 0; i < stage; i++) {
                raw(steps[i] + "\r\n");
            }
            if (stage == 2) {
                session.pending.acceptSender(session);
            }
            raw("QUIT\r\n");
            // before the greeting there is only the hello handler
            assertEquals("stage " + stage, 1, session.quits);
        }
    }

    @Test
    public void aMessageFarOverTheLimitIsCutOff() {
        listener.maxMessageSize(1000);
        connect(null);
        raw("EHLO c.example.com\r\nMAIL FROM:<a@example.com>\r\n"
                + "RCPT TO:<b@example.com>\r\nDATA\r\n");
        endpoint.clearResponses();
        StringBuilder block = new StringBuilder();
        while (block.length() < 65536) {
            block.append("0123456789012345678901234567890123456789\r\n");
        }
        // a little over: the client is left to finish, and answered then
        raw(block.toString());
        assertEquals("", codes());
        assertTrue(endpoint.isOpen());
        for (int i = 0; i < 20; i++) {
            raw(block.toString());
        }
        assertEquals("552", codes());
        assertTrue(!endpoint.isOpen());
        raw(".\r\nMAIL FROM:<c@example.com>\r\n");
        assertEquals("nothing more is answered", "552", codes());
    }

    @Test
    public void commandsSentBeforeTheGreetingWaitForIt() {
        Session session = new Session();
        session.delayGreeting = true;
        connect(session);
        raw("EHLO c.example.com\r\n");
        raw("MAIL FROM:<a@example.com>\r\n");
        assertEquals("", codes());
        session.connection.acceptConnection("mx ESMTP", session);
        // the handler is asked, rather than the server's defaults applied
        assertEquals(1, session.senders.size());
        assertEquals("220 250", codes());
        session.pending.acceptSender(session);
        assertEquals("220 250 250", codes());
    }

    private static final class TokenRealm implements SynchronousRealm {
        int calls;

        @Override
        public Realm forSelectorLoop(SelectorLoop loop) {
            return this;
        }

        @Override
        public Set<SaslMechanism> getSupportedSASLMechanisms() {
            return EnumSet.of(SaslMechanism.OAUTHBEARER);
        }

        @Override
        public boolean passwordMatch(String username, String password) {
            return false;
        }

        @Override
        public String getDigestHA1(String username, String realmName) {
            return null;
        }

        @Override
        public boolean isUserInRole(String username, String role) {
            return false;
        }

        // supports SCRAM, and knows no users
        @Override
        public Realm.ScramCredentials getScramCredentials(String username) {
            return null;
        }

        @Override
        public TokenValidationResult validateBearerToken(String token) {
            calls++;
            return TokenValidationResult.failure();
        }
    }

    /** A session that leaves the sender undecided. */
    // the SMTP handler interfaces still name EmailAddress, deprecated for removal
    @SuppressWarnings("removal")
    private static final class Session implements ClientConnected, HelloHandler, MailFromHandler,
            RecipientHandler {
        boolean refuseMessage;
        boolean delayGreeting;
        ConnectedState connection;
        int quits;
        int disconnections;
        final List<EmailAddress> senders = new ArrayList<EmailAddress>();
        MailFromState pending;

        @Override
        public void connected(ConnectedState state, Endpoint endpoint) {
            connection = state;
            if (!delayGreeting) {
                state.acceptConnection("mx ESMTP", this);
            }
        }

        @Override
        public void disconnected() {
            disconnections++;
        }

        @Override
        public void hello(HelloState state, boolean extended, String hostname) {
            state.acceptHello(this);
        }

        @Override
        public void quit() {
            quits++;
        }

        @Override
        public void tlsEstablished(SecurityInfo securityInfo) {
        }

        @Override
        public void authenticated(AuthenticateState state, Principal principal) {
            state.accept(this);
        }

        @Override
        public SmtpPipeline getPipeline() {
            return null;
        }

        @Override
        public void mailFrom(MailFromState state, EmailAddress sender, boolean smtputf8,
                DeliveryRequirements requirements) {
            senders.add(sender);
            pending = state;
        }

        @Override
        public void reset(ResetState state) {
        }

        @Override
        public void rcptTo(RecipientState state, EmailAddress recipient, MailboxFactory factory) {
            state.acceptRecipient(this);
        }

        @Override
        public void startMessage(MessageStartState state) {
            if (refuseMessage) {
                state.rejectMessageStorageFull(this);
            }
        }
    }

    private static final class Counting extends SmtpListener {
        int failures;

        @Override
        public void recordAuthFailure(SocketAddress remote, String username) {
            failures++;
        }
    }
}
