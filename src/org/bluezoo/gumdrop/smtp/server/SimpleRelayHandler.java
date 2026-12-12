/*
 * SimpleRelayHandler.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.bluezoo.gumdrop.util.EmptyX509TrustManager;
import org.bluezoo.gumdrop.util.PrivateAddresses;
import org.bluezoo.gumdrop.smtp.DsnNotify;
import org.bluezoo.gumdrop.smtp.DsnReturn;
import org.bluezoo.gumdrop.smtp.DsnRecipientParameters;
import org.bluezoo.gumdrop.dns.client.ResolveCallback;
import java.util.Set;
import java.util.Locale;
import java.util.HashSet;
import java.time.format.DateTimeFormatter;
import java.time.ZonedDateTime;
import java.nio.charset.StandardCharsets;
import java.net.SocketAddress;
import java.net.InetSocketAddress;
import java.net.InetAddress;

import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.security.Principal;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.smtp.DeliveryRequirements;
import org.bluezoo.gumdrop.smtp.SmtpPipeline;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.smtp.client.SmtpClientProtocolHandler;
import org.bluezoo.gumdrop.smtp.client.*;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * A simple SMTP relay handler that accepts messages and forwards them. It is
 * an example of how to use the API, not a mail transfer agent.
 *
 * <p>This handler provides a basic MTA relay implementation:
 * <ul>
 *   <li>Accepts all connections, senders, and recipients</li>
 *   <li>Buffers incoming messages in memory</li>
 *   <li>Looks up MX records for recipient domains</li>
 *   <li>Delivers messages via SMTP client</li>
 * </ul>
 *
 * <p>{@code STARTTLS} is used whenever the next server offers it. The server's
 * certificate is only verified for a message sent with {@code REQUIRETLS}
 * (RFC 8689), which is refused rather than sent without it. For other messages
 * the encryption protects against someone listening, not against someone who
 * can impersonate the server, and a server with which TLS fails is sent the
 * message in the clear (RFC 7435).
 *
 * <p>The mail exchangers of the recipient's domain are tried in order of
 * preference, up to five, moving on only when a connection cannot be made or
 * no greeting comes (RFC 5321 section 5.1).
 *
 * <h4>No retry</h4>
 *
 * <p>There is no spool, queue or other storage, so <strong>nothing is ever
 * retried</strong>. A message is held in memory and each delivery is tried
 * once, while the client waits:
 * <ul>
 *   <li>If no recipient could be delivered to, the client is told so,
 *       temporarily or permanently. After a temporary refusal, trying again
 *       is up to the client.</li>
 *   <li>If some could and others could not, the message is accepted and a
 *       delivery status notification (RFC 3464) is sent to the sender for the
 *       rest. They are given up on, even where the failure was temporary.</li>
 *   <li>The notification is also tried only once. If it cannot be delivered,
 *       or the process stops first, it is lost.</li>
 * </ul>
 *
 * <p>A relay that has to keep trying (RFC 5321 section 4.5.4.1) needs a
 * persistent queue, which Gumdrop does not provide. Anyone can name any sender, so on an open relay such notifications can be
 * made to go to a third party.
 *
 * <p>Mail exchangers at loopback, link-local and private addresses are not
 * connected to, since the sender of a message chooses them. A relay that is
 * meant to reach them must say so with {@link #allowPrivateAddresses}.
 *
 * <p><strong>Security warning:</strong> This handler is an <em>open
 * relay</em>: it accepts mail from any sender to any recipient and
 * forwards it without authentication or access control. Exposing it to
 * untrusted networks will result in spam abuse. It is intended only for
 * development, testing, and closed internal environments. Production
 * deployments must add:
 * <ul>
 *   <li>Authentication and access control</li>
 *   <li>Rate limiting and abuse prevention</li>
 *   <li>Persistent queue for retry handling</li>
 *   <li>SPF/DKIM/DMARC validation</li>
 *   <li>Content filtering</li>
 * </ul>
 *
 * <h4>Configuration</h4>
 * <pre>{@code
 * SmtpServer server = SmtpServer.compose()
 *         .listener(new SmtpListener().port(25).bindWildcard())
 *         .sessionProvider(new SimpleRelaySessionProvider()
 *                 .hostname("relay.example.com"))
 *         .server();
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc5321#section-3.7">RFC 5321 section 3.7</a> (mail relay)
 * @see org.bluezoo.gumdrop.smtp.server.SimpleRelaySessionProvider
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class SimpleRelayHandler implements ClientConnected, HelloHandler,
        MailFromHandler, RecipientHandler, MessageDataHandler {

    private Endpoint endpoint;

    /** Default SMTP port for outbound relay delivery (RFC 5321). */
    public static final int DEFAULT_DELIVERY_PORT = 25;

    private static final Logger LOGGER = Logger.getLogger(SimpleRelayHandler.class.getName());

    private EventLogger events() {
        return (endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig()).getLogger(SimpleRelayHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.smtp.L10N");

    private final DnsResolver dnsResolver;
    private final String localHostname;
    private final int deliveryPort;

    /** How long a downstream server may be silent (RFC 5321 section 4.5.3.2). */
    private static final long REPLY_TIMEOUT_MS = 300000L;

    /** A message that has been through more hops than this is going round. */
    private static final int MAX_HOPS = 50;

    private boolean allowPrivateAddresses;
    private TcpTransportFactory transportFactory;
    private TcpTransportFactory opportunisticFactory;
    private String heloName;

    // Transaction state
    private EmailAddress sender;
    private DeliveryRequirements deliveryRequirements;
    private List<EmailAddress> recipients;
    private MessageBufferPipeline pipeline;
    private final Set<EmailAddress> neverNotify = new HashSet<EmailAddress>();
    private final Map<EmailAddress, DsnRecipientParameters> dsnParameters =
            new HashMap<EmailAddress, DsnRecipientParameters>();

    /**
     * Creates a new relay handler.
     *
     * @param dnsResolver the DNS resolver for MX lookups
     * @param localHostname the local hostname for EHLO
     */
    public SimpleRelayHandler(DnsResolver dnsResolver, String localHostname) {
        this(dnsResolver, localHostname, DEFAULT_DELIVERY_PORT);
    }

    /**
     * Creates a new relay handler with a non-default outbound SMTP port.
     *
     * @param dnsResolver the DNS resolver for MX lookups
     * @param localHostname the local hostname for EHLO
     * @param deliveryPort the TCP port for outbound SMTP delivery to MX hosts
     */
    public SimpleRelayHandler(DnsResolver dnsResolver, String localHostname,
                              int deliveryPort) {
        if (deliveryPort <= 0 || deliveryPort > 65535) {
            throw new IllegalArgumentException("deliveryPort: " + deliveryPort);
        }
        this.dnsResolver = dnsResolver;
        this.localHostname = localHostname;
        this.deliveryPort = deliveryPort;
        this.recipients = new ArrayList<EmailAddress>();
    }

    /**
     * Allows delivery to loopback, link-local and private addresses, which a
     * relay within a closed network needs. Off by default.
     *
     * @param allow whether to connect to such addresses
     */
    public void allowPrivateAddresses(boolean allow) {
        this.allowPrivateAddresses = allow;
    }

    // -------------------------------------------------------------------------
    // ClientConnected
    // -------------------------------------------------------------------------

    @Override
    public void connected(ConnectedState state, Endpoint endpoint) {
        this.endpoint = endpoint;
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.client_connected"), endpoint.getRemoteAddress()));
        }
        state.acceptConnection(localHostname + " ESMTP SimpleRelay", this);
    }

    @Override
    public void disconnected() {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("relay.fine.client_disconnected"));
        }
        resetTransaction();
    }

    // -------------------------------------------------------------------------
    // HelloHandler
    // -------------------------------------------------------------------------

    @Override
    public void hello(HelloState state, boolean extended, String hostname) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.client_helo"), hostname));
        }
        this.heloName = hostname;
        state.acceptHello(this);
    }

    @Override
    public void tlsEstablished(SecurityInfo securityInfo) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.tls_established"), securityInfo.getProtocol(), securityInfo.getCipherSuite()));
        }
    }

    @Override
    public void authenticated(AuthenticateState state, Principal principal) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.authenticated"), principal.getName()));
        }
        state.accept(this);
    }

    // -------------------------------------------------------------------------
    // MailFromHandler
    // -------------------------------------------------------------------------

    @Override
    public SmtpPipeline getPipeline() {
        pipeline = new MessageBufferPipeline();
        return pipeline;
    }

    @Override
    public void mailFrom(MailFromState state, EmailAddress sender, boolean smtputf8,
                         DeliveryRequirements deliveryRequirements) {
        this.sender = sender;
        this.deliveryRequirements = deliveryRequirements;
        this.recipients.clear();
        this.neverNotify.clear();
        this.dsnParameters.clear();

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.mail_from"), sender != null ? sender : "<>"));
            if (deliveryRequirements != null && !deliveryRequirements.isEmpty()) {
                logDeliveryRequirements(deliveryRequirements);
            }
        }
        
        // Validate delivery requirements we can't fulfill
        // FUTURERELEASE requires a scheduled queue, which this simple relay doesn't have
        if (deliveryRequirements != null && deliveryRequirements.isFutureRelease()) {
            // A production MTA would store the message in a scheduled queue
            // and release it at getReleaseTime(). This simple relay doesn't
            // support holding messages, so we reject.
            state.rejectSenderPolicy("FUTURERELEASE not supported by this relay", this);
            return;
        }
        
        // DELIVERBY would require deadline tracking and bounce generation
        // We accept it but log a warning that we won't enforce the deadline
        if (deliveryRequirements != null && deliveryRequirements.hasDeliverByDeadline()) {
            // A production MTA would track the deadline and bounce the
            // message if it cannot be delivered in time. This simple relay
            // accepts but doesn't enforce the deadline.
            events().warn("warn.deliverby_not_enforced").emit();
        }
        
        // MT-PRIORITY would require a priority queue for message processing
        // We accept it but don't prioritize
        if (deliveryRequirements != null && deliveryRequirements.hasPriority()) {
            // A production MTA would use priority queues to process higher
            // priority messages first. This simple relay uses FIFO ordering.
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(
                        L10N.getString("relay.fine.mt_priority"),
                        deliveryRequirements.getPriority()));
            }
        }
        
        state.acceptSender(this);
    }
    
    private void logDeliveryRequirements(DeliveryRequirements req) {
        StringBuilder sb = new StringBuilder("Delivery requirements:");
        if (req.isRequireTls()) {
            sb.append(" REQUIRETLS");
        }
        if (req.hasPriority()) {
            sb.append(" MT-PRIORITY=").append(req.getPriority());
        }
        if (req.isFutureRelease()) {
            sb.append(" FUTURERELEASE=").append(req.getReleaseTime());
        }
        if (req.hasDeliverByDeadline()) {
            sb.append(" DELIVERBY=").append(req.getDeliverByDeadline());
            sb.append(req.isDeliverByReturn() ? " (R)" : " (N)");
        }
        if (req.getDsnReturn() != null) {
            sb.append(" RET=").append(req.getDsnReturn());
        }
        if (req.getDsnEnvelopeId() != null) {
            sb.append(" ENVID=").append(req.getDsnEnvelopeId());
        }
        LOGGER.fine(sb.toString());
    }

    @Override
    public void reset(ResetState state) {
        resetTransaction();
        state.acceptReset(this);
    }

    @Override
    public void quit() {
        resetTransaction();
    }

    // -------------------------------------------------------------------------
    // RecipientHandler
    // -------------------------------------------------------------------------

    @Override
    public void rcptTo(RecipientState state, EmailAddress recipient, MailboxFactory factory) {
        recipients.add(recipient);
        DsnRecipientParameters dsn = state.getRecipientDsnParameters();
        if (dsn != null && dsn.isNotifyNever()) {
            neverNotify.add(recipient);
        }
        if (dsn != null && dsn.hasParameters()) {
            dsnParameters.put(recipient, dsn);
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.rcpt_to"), recipient));
        }
        state.acceptRecipient(this);
    }

    @Override
    public void startMessage(MessageStartState state) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.data_started"), recipients.size()));
        }
        state.acceptMessage(this);
    }

    // -------------------------------------------------------------------------
    // MessageDataHandler
    // -------------------------------------------------------------------------

    @Override
    public void messageContent(ByteBuffer content) {
        // Content is captured via the pipeline, not this method
    }

    @Override
    public void messageComplete(MessageEndState state) {
        byte[] messageData = pipeline.getMessageData();
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.message_complete"), messageData.length));
        }

        // RFC 8601 section 5: results claiming to be ours are not ours
        AuthenticationResultsFilter filter = new AuthenticationResultsFilter(localHostname);
        messageData = concatenate(filter.filter(messageData), filter.end());

        if (countHops(messageData) > MAX_HOPS) {
            events().warn("warn.mail_loop").emit();
            state.rejectMessagePermanent("5.4.6 Too many hops", this);
            resetTransaction();
            return;
        }
        byte[] traced = concatenate(receivedHeader(), messageData);

        DeliveryContext ctx = new DeliveryContext(state, sender,
                new ArrayList<EmailAddress>(recipients),
                new HashSet<EmailAddress>(neverNotify),
                new HashMap<EmailAddress, DsnRecipientParameters>(dsnParameters),
                traced, deliveryRequirements);
        ctx.deliverNext();
    }

    // The Received fields in the header section
    private static int countHops(byte[] message) {
        int hops = 0;
        int start = 0;
        while (start < message.length) {
            int end = start;
            while (end < message.length && message[end] != '\n') {
                end++;
            }
            if (end == start || message[start] == '\r') {
                break;
            }
            if (end - start > 9 && new String(message, start, 9, StandardCharsets.ISO_8859_1)
                    .equalsIgnoreCase("Received:")) {
                hops++;
            }
            start = end + 1;
        }
        return hops;
    }

    // RFC 5321 section 4.4: each relay records the hop
    private byte[] receivedHeader() {
        StringBuilder sb = new StringBuilder("Received: from ");
        sb.append(heloName != null ? heloName : "unknown");
        SocketAddress remote = endpoint != null ? endpoint.getRemoteAddress() : null;
        if (remote instanceof InetSocketAddress
                && ((InetSocketAddress) remote).getAddress() != null) {
            sb.append(" ([").append(((InetSocketAddress) remote).getAddress()
                    .getHostAddress()).append("])");
        }
        sb.append("\r\n\tby ").append(localHostname).append(" with ESMTP;\r\n\t");
        sb.append(now()).append("\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String now() {
        return DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US)
                .format(ZonedDateTime.now());
    }

    private static byte[] concatenate(byte[] first, byte[] second) {
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    @Override
    public void messageAborted() {
        events().warn("warn.message_aborted").emit();
        resetTransaction();
    }

    @Override
    public boolean wantsPause() {
        return false;
    }

    @Override
    public void setResumeCallback(Runnable callback) {
        // Relay handler never pauses
    }

    // -------------------------------------------------------------------------
    // Helper methods
    // -------------------------------------------------------------------------

    private void resetTransaction() {
        sender = null;
        deliveryRequirements = null;
        recipients.clear();
        neverNotify.clear();
        dsnParameters.clear();
        pipeline = null;
    }

    private Map<String, List<EmailAddress>> groupByDomain(List<EmailAddress> recipients) {
        Map<String, List<EmailAddress>> byDomain = new HashMap<String, List<EmailAddress>>();
        for (EmailAddress rcpt : recipients) {
            String domain = rcpt.getDomain().toLowerCase();
            List<EmailAddress> list = byDomain.get(domain);
            if (list == null) {
                list = new ArrayList<EmailAddress>();
                byDomain.put(domain, list);
            }
            list.add(rcpt);
        }
        return byDomain;
    }

    /**
     * Opens the outbound SMTP connection to an MX host and attaches the
     * delivery protocol handler to it. Package-private so unit tests can
     * substitute an in-memory endpoint for the real socket.
     *
     * @param host the MX host to deliver to, whose name TLS is to verify
     * @param address the address of that host to connect to
     * @param endpointHandler the SMTP client protocol handler for the connection
     * @param authenticate whether TLS must verify the server's certificate
     * @throws IOException if the transport cannot be started or opened
     */
    void connectDelivery(String host, InetAddress address,
                         SmtpClientProtocolHandler endpointHandler, boolean authenticate)
            throws IOException {
        TcpTransportFactory factory = authenticate ? transportFactory : opportunisticFactory;
        if (factory == null) {
            factory = new TcpTransportFactory();
            if (authenticate) {
                transportFactory = factory;
            } else {
                // Encrypting against someone listening is worth having even
                // when the server cannot be authenticated (RFC 7435)
                factory.setTrustManager(new EmptyX509TrustManager());
                factory.setVerifyHostname(false);
                opportunisticFactory = factory;
            }
            factory.start();
        }
        SelectorLoop loop = dnsResolver.getSelectorLoop();
        endpointHandler.setIdleTimeoutMs(REPLY_TIMEOUT_MS);
        factory.connect(loop.getGumdrop(), address, deliveryPort, host,
                endpointHandler, loop);
    }

    // -------------------------------------------------------------------------
    // Message buffer pipeline
    // -------------------------------------------------------------------------

    /**
     * Pipeline that buffers message content to memory.
     */
    private static class MessageBufferPipeline implements SmtpPipeline {

        private final ByteArrayOutputStream buffer;
        private final BufferChannel channel;

        MessageBufferPipeline() {
            this.buffer = new ByteArrayOutputStream(8192);
            this.channel = new BufferChannel(buffer);
        }

        @Override
        public void mailFrom(EmailAddress sender) {
            // No-op
        }

        @Override
        public void rcptTo(EmailAddress recipient) {
            // No-op
        }

        @Override
        public WritableByteChannel getMessageChannel() {
            return channel;
        }

        @Override
        public void endData() {
            // No-op - message is ready
        }

        @Override
        public void reset() {
            buffer.reset();
        }

        byte[] getMessageData() {
            return buffer.toByteArray();
        }
    }

    /**
     * WritableByteChannel wrapper for ByteArrayOutputStream.
     */
    private static class BufferChannel implements WritableByteChannel {

        private final ByteArrayOutputStream buffer;
        private boolean open = true;

        BufferChannel(ByteArrayOutputStream buffer) {
            this.buffer = buffer;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            int remaining = src.remaining();
            if (src.hasArray()) {
                buffer.write(src.array(), src.arrayOffset() + src.position(), remaining);
                src.position(src.limit());
            } else {
                byte[] temp = new byte[remaining];
                src.get(temp);
                buffer.write(temp);
            }
            return remaining;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() throws IOException {
            open = false;
        }
    }

    // -------------------------------------------------------------------------
    // Delivery context
    // -------------------------------------------------------------------------

    /** A recipient that could not be delivered to. */
    private static final class Failure {
        final EmailAddress recipient;
        final boolean permanent;
        final String status;
        final String diagnostic;

        Failure(EmailAddress recipient, boolean permanent, String status, String diagnostic) {
            this.recipient = recipient;
            this.permanent = permanent;
            this.status = status;
            this.diagnostic = diagnostic;
        }
    }

    /**
     * Manages asynchronous delivery to multiple domains.
     */
    private class DeliveryContext {

        // null when what is being delivered is a bounce
        private final MessageEndState endState;
        private final EmailAddress from;
        private final List<String> domains;
        private final Map<String, List<EmailAddress>> recipientsByDomain;
        private final Set<EmailAddress> never;
        private final Map<EmailAddress, DsnRecipientParameters> dsn;
        private final byte[] messageData;
        private final DeliveryRequirements requirements;
        private final List<Failure> failures = new ArrayList<Failure>();
        private int currentDomainIndex;
        private int successCount;

        DeliveryContext(MessageEndState endState, EmailAddress from,
                        List<EmailAddress> to, Set<EmailAddress> never,
                        Map<EmailAddress, DsnRecipientParameters> dsn,
                        byte[] messageData, DeliveryRequirements requirements) {
            this.dsn = dsn;
            this.endState = endState;
            this.from = from;
            this.recipientsByDomain = groupByDomain(to);
            this.domains = new ArrayList<String>(recipientsByDomain.keySet());
            this.never = never;
            this.messageData = messageData;
            this.requirements = requirements;
        }

        boolean requiresTls() {
            return requirements != null && requirements.isRequireTls();
        }

        void deliverNext() {
            if (currentDomainIndex >= domains.size()) {
                deliveryComplete();
                return;
            }
            String domain = domains.get(currentDomainIndex);
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.mx_lookup"), domain));
            }
            dnsResolver.queryMX(domain, new MXQueryCallback(domain,
                    recipientsByDomain.get(domain)));
        }

        // Every recipient of the current domain has failed alike
        private void failDomain(boolean permanent, String status, String diagnostic) {
            List<EmailAddress> list = recipientsByDomain.get(domains.get(currentDomainIndex));
            for (int i = 0; i < list.size(); i++) {
                failures.add(new Failure(list.get(i), permanent, status, diagnostic));
            }
            nextDomain();
        }

        private void nextDomain() {
            currentDomainIndex++;
            deliverNext();
        }

        private void deliveryComplete() {
            events().info("info.delivery_complete")
                    .attr("success_count", successCount)
                    .attr("fail_count", failures.size()).emit();

            if (endState == null) {
                // a bounce that cannot be delivered is dropped
                if (!failures.isEmpty()) {
                    events().warn("warn.bounce_failed")
                            .attr("reason", failures.get(0).diagnostic).emit();
                }
                return;
            }
            if (successCount == 0 && !failures.isEmpty()) {
                // nothing has been delivered, so the client can be told
                boolean permanent = true;
                for (int i = 0; i < failures.size(); i++) {
                    permanent &= failures.get(i).permanent;
                }
                if (permanent) {
                    endState.rejectMessagePermanent("Delivery failed to all recipients",
                            SimpleRelayHandler.this);
                } else {
                    endState.rejectMessageTemporary("Delivery failed to all recipients",
                            SimpleRelayHandler.this);
                }
                resetTransaction();
                return;
            }
            endState.acceptMessageDelivery(null, SimpleRelayHandler.this);
            resetTransaction();
            bounce();
        }

        // RFC 5321 section 6.1: having accepted the message, say what became
        // of the recipients it did not reach
        private void bounce() {
            List<Failure> report = new ArrayList<Failure>();
            for (int i = 0; i < failures.size(); i++) {
                if (!never.contains(failures.get(i).recipient)) {
                    report.add(failures.get(i));
                }
            }
            if (report.isEmpty() || from == null) {
                return;
            }
            boolean full = requirements != null
                    && requirements.getDsnReturn() == DsnReturn.FULL;
            byte[] notification = DeliveryStatusNotification.build(localHostname,
                    from.getEnvelopeAddress(), recipientAddresses(report),
                    statuses(report), diagnostics(report), full, messageData);
            new DeliveryContext(null, null, Collections.singletonList(from),
                    Collections.<EmailAddress>emptySet(),
                    Collections.<EmailAddress, DsnRecipientParameters>emptyMap(), notification, null).deliverNext();
        }

        private class MXQueryCallback implements DnsQueryCallback {

            private final String domain;
            private final List<EmailAddress> domainRecipients;

            MXQueryCallback(String domain, List<EmailAddress> recipients) {
                this.domain = domain;
                this.domainRecipients = recipients;
            }

            @Override
            public void onResponse(DnsMessage response) {
                int rcode = response.getRcode();
                if (rcode == DnsMessage.RCODE_NXDOMAIN) {
                    failDomain(true, "5.1.2", "No such domain");
                    return;
                }
                if (rcode != DnsMessage.RCODE_NOERROR) {
                    failDomain(false, "4.4.3", "MX lookup failed");
                    return;
                }
                List<MXRecord> mxRecords = new ArrayList<MXRecord>();
                List<DnsResourceRecord> answers = response.getAnswers();
                for (int i = 0; i < answers.size(); i++) {
                    DnsResourceRecord rr = answers.get(i);
                    if (rr.getType() == DnsType.MX) {
                        mxRecords.add(new MXRecord(rr.getMXPreference(), rr.getMXExchange()));
                    }
                }
                List<String> hosts = new ArrayList<String>();
                if (!mxRecords.isEmpty()) {
                    Collections.sort(mxRecords);
                    String first = mxRecords.get(0).exchange;
                    // RFC 7505: the domain takes no mail
                    if (first == null || first.isEmpty() || ".".equals(first)) {
                        failDomain(true, "5.1.10", "Domain does not accept mail");
                        return;
                    }
                    // in order of preference, as far as is worth trying
                    for (int i = 0; i < mxRecords.size() && hosts.size() < MAX_MX_HOSTS; i++) {
                        String exchange = mxRecords.get(i).exchange;
                        if (exchange != null && !exchange.isEmpty() && !".".equals(exchange)
                                && !hosts.contains(exchange)) {
                            hosts.add(exchange);
                        }
                    }
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.mx_host"), domain, hosts.get(0)));
                    }
                } else {
                    hosts.add(domain);
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(L10N.getString("relay.fine.no_mx_records"), domain));
                    }
                }
                resolveHost(hosts, 0, domainRecipients);
            }

            @Override
            public void onError(String error) {
                events().warn("warn.mx_lookup_failed")
                        .attr("domain", domain)
                        .attr("error", error).emit();
                failDomain(false, "4.4.3", "MX lookup failed");
            }
        }

        // The addresses are looked up here so that they can be checked: the
        // name alone says nothing about where it leads
        private void resolveHost(final List<String> hosts, final int hostIndex,
                                 final List<EmailAddress> domainRecipients) {
            final String host = hosts.get(hostIndex);
            dnsResolver.resolve(host, new ResolveCallback() {
                @Override
                public void onResolved(List<InetAddress> addresses) {
                    List<InetAddress> allowed = new ArrayList<InetAddress>();
                    for (int i = 0; i < addresses.size(); i++) {
                        if (allowPrivateAddresses || !PrivateAddresses.isPrivate(addresses.get(i))) {
                            allowed.add(addresses.get(i));
                        }
                    }
                    if (allowed.isEmpty()) {
                        events().warn("warn.blocked_address").attr("host", host).emit();
                        if (hostIndex + 1 < hosts.size()) {
                            resolveHost(hosts, hostIndex + 1, domainRecipients);
                            return;
                        }
                        failDomain(true, "5.4.4", "Mail exchanger address is not permitted");
                        return;
                    }
                    connect(hosts, hostIndex, allowed, 0, domainRecipients, false);
                }

                @Override
                public void onError(String error) {
                    events().warn("warn.cannot_connect")
                            .attr("host", host)
                            .attr("reason", error).emit();
                    if (hostIndex + 1 < hosts.size()) {
                        resolveHost(hosts, hostIndex + 1, domainRecipients);
                        return;
                    }
                    failDomain(false, "4.4.4", "Mail exchanger cannot be found");
                }
            });
        }

        private void connect(List<String> hosts, int hostIndex, List<InetAddress> addresses,
                             int index, List<EmailAddress> domainRecipients, boolean plaintext) {
            String host = hosts.get(hostIndex);
            DeliveryHandler handler = new DeliveryHandler(hosts, hostIndex, addresses, index,
                    domainRecipients, plaintext);
            SmtpClientProtocolHandler client = new SmtpClientProtocolHandler(handler);
            handler.client = client;
            try {
                connectDelivery(host, addresses.get(index), client, requiresTls());
            } catch (IOException e) {
                events().warn("warn.cannot_connect")
                        .attr("host", host)
                        .attr("reason", e.getMessage()).emit();
                handler.lost(e.getMessage());
            }
        }

        /**
         * SMTP client handler for delivery.
         */
        private class DeliveryHandler implements RemoteGreeting, EhloReplyHandler,
                HeloReplyHandler, StarttlsReplyHandler,
                MailFromReplyHandler, RcptToReplyHandler,
                DataReplyHandler, MessageReplyHandler {

            private final List<String> hosts;
            private final int hostIndex;
            private final String host;
            private final List<InetAddress> addresses;
            private final int addressIndex;
            private final List<EmailAddress> domainRecipients;
            // those refused one by one
            private final Set<EmailAddress> refused = new HashSet<EmailAddress>();
            private SmtpClientProtocolHandler client;
            private int recipientIndex;
            private boolean greeted;
            private boolean completed;
            private boolean tlsEstablished;
            // upgrading a connection that need not have been encrypted
            private boolean upgrading;
            private final boolean plaintext;

            DeliveryHandler(List<String> hosts, int hostIndex, List<InetAddress> addresses,
                            int addressIndex, List<EmailAddress> recipients, boolean plaintext) {
                this.plaintext = plaintext;
                this.hosts = hosts;
                this.hostIndex = hostIndex;
                this.host = hosts.get(hostIndex);
                this.addresses = addresses;
                this.addressIndex = addressIndex;
                this.domainRecipients = recipients;
            }

            // The connection came to nothing: before the greeting, the next
            // address may do better
            void lost(String reason) {
                if (completed) {
                    return;
                }
                if (retryInTheClear()) {
                    return;
                }
                if (!greeted && addressIndex + 1 < addresses.size()) {
                    completed = true;
                    connect(hosts, hostIndex, addresses, addressIndex + 1, domainRecipients, plaintext);
                    return;
                }
                // nothing answered at this exchanger, so the next may
                if (!greeted && hostIndex + 1 < hosts.size()) {
                    completed = true;
                    resolveHost(hosts, hostIndex + 1, domainRecipients);
                    return;
                }
                fail(false, "4.4.2", reason);
            }

            private MailFromParams mailFromParams() {
                if (requirements == null || !requirements.hasDsnParameters()) {
                    return null;
                }
                MailFromParams params = new MailFromParams();
                if (requirements.getDsnReturn() != null) {
                    params.ret = requirements.getDsnReturn().name();
                }
                if (requirements.getDsnEnvelopeId() != null) {
                    params.envid = xtext(requirements.getDsnEnvelopeId());
                }
                return params;
            }

            // RCPT TO with the NOTIFY and ORCPT the sender gave for it
            private void rcptTo(ClientEnvelopeState state) {
                EmailAddress recipient = domainRecipients.get(recipientIndex++);
                DsnRecipientParameters params = dsn.get(recipient);
                if (params == null) {
                    state.rcptTo(recipient, this);
                    return;
                }
                String notify = null;
                if (!params.getNotify().isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (DsnNotify n : params.getNotify()) {
                        if (sb.length() > 0) {
                            sb.append(',');
                        }
                        sb.append(n.name());
                    }
                    notify = sb.toString();
                }
                String orcpt = params.hasOrcpt()
                        ? params.getOrcptType() + ";" + xtext(params.getOrcptAddress()) : null;
                state.rcptTo(recipient, notify, orcpt, this);
            }

            // Encryption was only a preference, so a server that cannot manage
            // it still gets the message
            private boolean retryInTheClear() {
                if (!upgrading) {
                    return false;
                }
                completed = true;
                events().warn("warn.opportunistic_tls_failed").attr("host", host).emit();
                connect(hosts, hostIndex, addresses, addressIndex, domainRecipients, true);
                return true;
            }

            // Ends this domain, failing all not already refused
            private void fail(boolean permanent, String status, String diagnostic) {
                if (completed) {
                    return;
                }
                completed = true;
                for (int i = 0; i < domainRecipients.size(); i++) {
                    EmailAddress recipient = domainRecipients.get(i);
                    if (!refused.contains(recipient)) {
                        failures.add(new Failure(recipient, permanent, status, diagnostic));
                    }
                }
                nextDomain();
            }

            private void refuse(boolean permanent, ClientEnvelopeState state) {
                EmailAddress recipient = domainRecipients.get(recipientIndex - 1);
                events().warn(permanent ? "warn.rcpt_rejected" : "warn.rcpt_temp_failure")
                        .attr("recipient", String.valueOf(recipient)).emit();
                refused.add(recipient);
                failures.add(new Failure(recipient, permanent,
                        permanent ? "5.1.1" : "4.2.0", "Recipient refused by " + host));
                if (recipientIndex < domainRecipients.size()) {
                    rcptTo(state);
                } else if (state.hasAcceptedRecipients()) {
                    ((ClientEnvelopeReady) state).data(this);
                } else {
                    completed = true;
                    state.quit();
                    nextDomain();
                }
            }

            @Override
            public void onConnected(Endpoint endpoint) {
                // Handled by handleGreeting
            }

            @Override
            public void onError(Exception cause) {
                if (completed) {
                    return;
                }
                events().warn("warn.delivery_error").attr("reason", cause.getMessage()).emit();
                client.close();
                if (cause.getCause() instanceof IllegalArgumentException) {
                    // the next server would be no different for this address
                    fail(true, "5.6.7", cause.getCause().getMessage());
                } else {
                    lost(cause.getMessage());
                }
            }

            @Override
            public void onDisconnected() {
                lost("Connection closed by " + host);
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                // Security upgrade completed
            }

            @Override
            public void handleServiceClosing(String message) {
                if (!completed) {
                    events().warn("warn.service_closing").attr("message", message).emit();
                    fail(false, "4.3.2", message);
                }
            }

            @Override
            public void handleGreeting(ClientHelloState hello, String message, boolean esmtp) {
                greeted = true;
                hello.ehlo(localHostname, this);
            }

            @Override
            public void handleServiceUnavailable(String message) {
                if (!completed) {
                    events().warn("warn.service_unavailable").attr("message", message).emit();
                    fail(false, "4.3.2", message);
                }
            }

            @Override
            public void handleEhlo(ClientSession session, boolean starttls, long maxSize,
                                   List<String> authMethods, boolean pipelining) {
                if (requiresTls() && !tlsEstablished) {
                    if (starttls) {
                        if (LOGGER.isLoggable(Level.FINE)) {
                            LOGGER.fine(L10N.getString("relay.fine.requiretls_upgrading"));
                        }
                        session.starttls(this);
                        return;
                    }
                    // Must not be sent in the clear
                    events().warn("warn.requiretls_no_starttls")
                            .attr("recipient_count", domainRecipients.size()).emit();
                    session.quit();
                    fail(true, "5.7.10", host + " does not offer STARTTLS");
                    return;
                }
                if (starttls && !tlsEstablished && !plaintext) {
                    upgrading = true;
                    session.starttls(this);
                    return;
                }
                // RET and ENVID are only sent to a server that offers DSN, which
                // the client checks
                session.mailFrom(from, 0L, mailFromParams(), this);
            }

            @Override
            public void handleEhloNotSupported(ClientHelloState hello) {
                // HELO doesn't support STARTTLS, so if REQUIRETLS is set we must fail
                if (requiresTls()) {
                    events().warn("warn.requiretls_no_esmtp").emit();
                    hello.quit();
                    fail(true, "5.7.10", host + " does not offer STARTTLS");
                    return;
                }
                hello.helo(localHostname, this);
            }

            @Override
            public void handleTlsEstablished(ClientPostTls postTls) {
                tlsEstablished = true;
                upgrading = false;
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(L10N.getString("relay.fine.tls_reissue_ehlo"));
                }
                // Must re-EHLO after STARTTLS per RFC 3207
                postTls.ehlo(localHostname, this);
            }

            @Override
            public void handleTlsUnavailable(ClientSession session) {
                if (requiresTls()) {
                    events().warn("warn.requiretls_handshake_failed").emit();
                    session.quit();
                    fail(false, "4.7.0", "TLS could not be negotiated with " + host);
                    return;
                }
                // refused, so the connection carries on as it was
                upgrading = false;
                session.mailFrom(from, DeliveryHandler.this);
            }

            @Override
            public void handleHelo(ClientSession session) {
                session.mailFrom(from, this);
            }

            @Override
            public void handleMailFromOk(ClientEnvelope envelope) {
                rcptTo(envelope);
            }

            @Override
            public void handleRcptToOk(ClientEnvelopeReady envelope) {
                if (recipientIndex < domainRecipients.size()) {
                    rcptTo(envelope);
                } else {
                    envelope.data(this);
                }
            }

            @Override
            public void handleTemporaryFailure(ClientEnvelopeState state) {
                refuse(false, state);
            }

            @Override
            public void handleRecipientRejected(ClientEnvelopeState state) {
                refuse(true, state);
            }

            @Override
            public void handleReadyForData(ClientMessageData data) {
                data.writeContent(ByteBuffer.wrap(messageData));
                data.endMessage(this);
            }

            @Override
            public void handleTemporaryFailure(ClientEnvelopeReady envelope) {
                events().warn("warn.data_temp_failure").emit();
                envelope.quit();
                fail(false, "4.0.0", "Refused for now by " + host);
            }

            @Override
            public void handlePermanentFailure(String message) {
                if (!completed && retryInTheClear()) {
                    return;
                }
                events().warn("warn.data_permanent_failure").attr("message", message).emit();
                fail(true, "5.0.0", message);
            }

            @Override
            public void handleMessageAccepted(String queueId, ClientSession session) {
                if (completed) {
                    return;
                }
                completed = true;
                events().info("info.message_accepted").attr("queue_id", queueId).emit();
                successCount += domainRecipients.size() - refused.size();
                session.quit();
                nextDomain();
            }

            @Override
            public void handleTemporaryFailure(ClientSession session) {
                events().warn("warn.message_temp_failure").emit();
                session.quit();
                fail(false, "4.0.0", "Refused for now by " + host);
            }

            @Override
            public void handlePermanentFailure(String message, ClientSession session) {
                events().warn("warn.message_permanent_failure").attr("message", message).emit();
                session.quit();
                fail(true, "5.0.0", message);
            }
        }
    }

    private static List<String> statuses(List<Failure> failures) {
        List<String> statuses = new ArrayList<String>();
        for (int i = 0; i < failures.size(); i++) {
            statuses.add(failures.get(i).status);
        }
        return statuses;
    }

    private static List<String> diagnostics(List<Failure> failures) {
        List<String> diagnostics = new ArrayList<String>();
        for (int i = 0; i < failures.size(); i++) {
            diagnostics.add(failures.get(i).diagnostic);
        }
        return diagnostics;
    }

    private static List<String> recipientAddresses(List<Failure> failures) {
        List<String> addresses = new ArrayList<String>();
        for (int i = 0; i < failures.size(); i++) {
            addresses.add(failures.get(i).recipient.getEnvelopeAddress());
        }
        return addresses;
    }

    /**
     * MX record with preference for sorting.
     */
    /** RFC 3461 section 4: a value as it is sent, with what is not plain written as hex. */
    private static String xtext(String value) {
        StringBuilder sb = new StringBuilder();
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            int c = bytes[i] & 0xff;
            if (c >= '!' && c <= '~' && c != '+' && c != '=') {
                sb.append((char) c);
            } else {
                sb.append('+').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return sb.toString();
    }

    /** The most mail exchangers tried for one domain. */
    private static final int MAX_MX_HOSTS = 5;

    private static class MXRecord implements Comparable<MXRecord> {
        final int preference;
        final String exchange;

        MXRecord(int preference, String exchange) {
            this.preference = preference;
            this.exchange = exchange;
        }

        @Override
        public int compareTo(MXRecord other) {
            return Integer.compare(this.preference, other.preference);
        }
    }

}

