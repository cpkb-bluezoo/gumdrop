/*
 * Pop3Listener.java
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

package org.bluezoo.gumdrop.pop3;

import org.bluezoo.gumdrop.util.CidrNetwork;
import java.util.List;
import java.io.IOException;
import java.nio.file.Path;

import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.auth.GssapiServer;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import java.net.InetAddress;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;
/**
 * TCP transport listener for POP3 connections.
 * This endpoint supports both standard POP3 (port 110) and POP3S (port 995),
 * with transparent SSL/TLS support and STARTTLS capability.
 *
 * <p>POP3 is defined in RFC 1939 with extensions in:
 * <ul>
 *   <li>RFC 1957 - Implementation notes and recommendations
 *   <li>RFC 2449 - POP3 Extension Mechanism
 *   <li>RFC 2595 - TLS for POP3 (STLS command)
 *   <li>RFC 6816 - POP3 Support for UTF-8
 *   <li>RFC 8314 - Cleartext considered obsolete (use TLS)
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc1939">RFC 1939 - POP3</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc2449">RFC 2449 - POP3 Extensions</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc2595">RFC 2595 - STLS</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc6816">RFC 6816 - UTF-8</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc8314">RFC 8314 - TLS</a>
 */
public class Pop3Listener extends TcpListener {

    private EventLogger events() {
        return eventTelemetry().getLogger(Pop3Listener.class, Pop3ProtocolHandler.L10N);
    }

    /**
     * The default POP3 port (cleartext or with STARTTLS).
     * RFC 1939 — standard POP3 port.
     */
    protected static final int POP3_DEFAULT_PORT = 110;

    /**
     * The default POP3S port (implicit TLS).
     * RFC 8314 section 3.3 — implicit TLS for POP3.
     */
    protected static final int POP3S_DEFAULT_PORT = 995;

    protected int port = -1;
    protected Realm realm;
    protected MailboxFactory mailboxFactory;
    protected long loginDelayMs = 0;
    protected long transactionTimeoutMs = 600000; // 10 minutes default
    protected boolean enableUTF8 = true;
    protected boolean enablePipelining = false;
    protected boolean requireTlsForAuth = true;
    protected int maxLoginAttempts = 5;

    // RFC 2449 section 6.5 — message retention policy (-1 = don't advertise)
    protected int expireDays = -1;

    // RFC 4752 — GSSAPI/Kerberos authentication
    protected GssapiServer gssapiServer;

    // Back-reference to the owning server (null when used standalone)
    private org.bluezoo.gumdrop.pop3.server.Pop3Server server;

    private org.bluezoo.gumdrop.pop3.server.Pop3ServerSessionProvider sessionProvider;

    // Metrics for this endpoint (null if telemetry is not enabled)
    private Pop3ServerMetrics metrics;

    /**
     * Returns a short description of this endpoint.
     */
    @Override
    public String getDescription() {
        return secure ? "pop3s" : "pop3";
    }

    /**
     * Returns the port number this endpoint is bound to.
     */
    @Override
    public int getPort() {
        return port;
    }

    /**
     * Sets the port. Returns {@code this} for fluent configuration.
     *
     * @param port the port number
     * @return this listener
     */
    public Pop3Listener port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public Pop3Listener bindWildcard() {
        super.bindWildcard();
        return this;
    }

    @Override
    public Pop3Listener addresses(InetAddress... addrs) {
        super.addresses(addrs);
        return this;
    }

    @Override
    public Pop3Listener secure(boolean flag) {
        super.secure(flag);
        return this;
    }

    @Override
    public Pop3Listener tls(TlsConfig tls) {
        super.tls(tls);
        return this;
    }

    @Override
    public Pop3Listener maxConnections(int max) {
        super.maxConnections(max);
        return this;
    }

    @Override
    public Pop3Listener maxConnectionsPerIP(int max) {
        super.maxConnectionsPerIP(max);
        return this;
    }

    @Override
    public Pop3Listener rateLimit(String rateLimit) {
        super.rateLimit(rateLimit);
        return this;
    }

    @Override
    public Pop3Listener maxAuthFailures(int max) {
        super.maxAuthFailures(max);
        return this;
    }

    @Override
    public Pop3Listener authLockoutTimeMs(long lockoutMs) {
        super.authLockoutTimeMs(lockoutMs);
        return this;
    }

    @Override
    public Pop3Listener allowedNetworks(List<CidrNetwork> allowedNetworks) {
        super.allowedNetworks(allowedNetworks);
        return this;
    }

    @Override
    public Pop3Listener blockedNetworks(List<CidrNetwork> blockedNetworks) {
        super.blockedNetworks(blockedNetworks);
        return this;
    }

    @Override
    public Pop3Listener name(String name) {
        super.name(name);
        return this;
    }

    @Override
    public Pop3Listener maxNetInSize(int size) {
        super.maxNetInSize(size);
        return this;
    }

    @Override
    public Pop3Listener maxNetOutSize(int size) {
        super.maxNetOutSize(size);
        return this;
    }

    @Override
    public Pop3Listener idleTimeoutMs(long idleTimeoutMs) {
        super.idleTimeoutMs(idleTimeoutMs);
        return this;
    }

    @Override
    public Pop3Listener readTimeoutMs(long readTimeoutMs) {
        super.readTimeoutMs(readTimeoutMs);
        return this;
    }

    @Override
    public Pop3Listener connectionTimeoutMs(long connectionTimeoutMs) {
        super.connectionTimeoutMs(connectionTimeoutMs);
        return this;
    }

    @Override
    public Pop3Listener maxDtlsPeers(int max) {
        super.maxDtlsPeers(max);
        return this;
    }

    /**
     * Returns the authentication realm.
     *
     * @return the realm for POP3 authentication, or null if no authentication
     */
    public Realm getRealm() {
        return realm;
    }

    /**
     * Sets the authentication realm for POP3 authentication.
     *
     * @param realm the realm to use for authentication
     * @return this
     */
    public Pop3Listener realm(Realm realm) {
        this.realm = realm;
        return this;
    }

    /**
     * Returns the GSSAPI server for Kerberos authentication (RFC 4752),
     * or null if GSSAPI is not configured.
     *
     * @return the GSSAPI server, or null
     */
    public GssapiServer getGSSAPIServer() {
        return gssapiServer;
    }

    /**
     * Sets the GSSAPI server for Kerberos authentication (RFC 4752).
     *
     * @param gssapiServer the GSSAPI server
     * @return this
     */
    public Pop3Listener gssapiServer(GssapiServer gssapiServer) {
        this.gssapiServer = gssapiServer;
        return this;
    }

    /**
     * Configures GSSAPI/Kerberos authentication (RFC 4752) by creating
     * a {@link GssapiServer} from the specified keytab and service
     * principal.
     *
     * @param keytabPath the path to the Kerberos keytab file
     * @param servicePrincipal the service principal name
     *        (e.g. "pop/mail.example.com@EXAMPLE.COM")
     * @throws IOException if the keytab cannot be read or credentials
     *         cannot be acquired
     */
    public Pop3Listener configureGSSAPI(Path keytabPath, String servicePrincipal)
            throws IOException {
        this.gssapiServer = new GssapiServer(keytabPath, servicePrincipal);
        return this;
    }

    /**
     * Returns the mailbox factory for this endpoint.
     *
     * @return the mailbox factory, or null if not configured
     */
    public MailboxFactory getMailboxFactory() {
        return mailboxFactory;
    }

    /**
     * Sets the mailbox factory for creating mailbox instances.
     * Each POP3 connection will use this factory to obtain a mailbox
     * for the authenticated user.
     *
     * @param mailboxFactory the factory to create mailbox instances
     * @return this
     */
    public Pop3Listener mailboxFactory(MailboxFactory mailboxFactory) {
        this.mailboxFactory = mailboxFactory;
        return this;
    }

    /**
     * Returns the login delay in milliseconds.
     * RFC 2449 section 4 recommends a minimum delay between failed
     * authentication attempts to slow down brute-force attacks.
     *
     * @return the login delay in milliseconds
     */
    public long getLoginDelayMs() {
        return loginDelayMs;
    }

    /**
     * Sets the login delay in milliseconds.
     * This is enforced after failed authentication attempts.
     *
     * @param loginDelayMs the delay in milliseconds (0 to disable)
     * @return this
     */
    public Pop3Listener loginDelayMs(long loginDelayMs) {
        this.loginDelayMs = loginDelayMs;
        return this;
    }

    /**
     * Returns the transaction timeout in milliseconds.
     * RFC 1939 section 3 recommends a minimum 10-minute timeout.
     *
     * @return the timeout in milliseconds
     */
    public long getTransactionTimeoutMs() {
        return transactionTimeoutMs;
    }

    /**
     * Sets the transaction timeout in milliseconds.
     *
     * @param transactionTimeoutMs the timeout in milliseconds
     * @return this
     */
    public Pop3Listener transactionTimeoutMs(long transactionTimeoutMs) {
        this.transactionTimeoutMs = transactionTimeoutMs;
        return this;
    }

    /**
     * Returns whether UTF-8 support is enabled (RFC 6816).
     *
     * @return true if UTF-8 is enabled
     */
    public boolean isEnableUTF8() {
        return enableUTF8;
    }

    /**
     * Sets whether UTF-8 support is enabled.
     * When enabled, the endpoint advertises UTF8 capability.
     *
     * @param enableUTF8 true to enable UTF-8
     * @return this
     */
    public Pop3Listener enableUTF8(boolean enableUTF8) {
        this.enableUTF8 = enableUTF8;
        return this;
    }

    /**
     * Returns whether command pipelining is enabled (RFC 2449
     * section 6.8).
     *
     * @return true if pipelining is enabled
     */
    public boolean isEnablePipelining() {
        return enablePipelining;
    }

    /**
     * Sets whether command pipelining is enabled.
     * When enabled, clients can send multiple commands without
     * waiting for responses.
     *
     * @param enablePipelining true to enable pipelining
     * @return this
     */
    public Pop3Listener enablePipelining(boolean enablePipelining) {
        this.enablePipelining = enablePipelining;
        return this;
    }

    /**
     * Returns whether passwords are refused until the connection is encrypted.
     *
     * @return true if authentication requires TLS where TLS is available
     */
    public boolean isRequireTlsForAuth() {
        return requireTlsForAuth;
    }

    /**
     * Sets whether {@code USER}, {@code PASS} and {@code AUTH} are refused on a
     * connection that is not encrypted, so that a password is never sent in the
     * clear (RFC 2595 section 4). The client is told to use {@code STLS} first.
     * On by default, and only has an effect where the listener has TLS
     * configured: without it the client has no way to encrypt the connection.
     *
     * @param requireTlsForAuth false to accept passwords in the clear
     * @return this
     */
    public Pop3Listener requireTlsForAuth(boolean requireTlsForAuth) {
        this.requireTlsForAuth = requireTlsForAuth;
        return this;
    }

    /**
     * Returns how many failed logins a connection may make before it is closed.
     *
     * @return the limit, or 0 for none
     */
    public int getMaxLoginAttempts() {
        return maxLoginAttempts;
    }

    /**
     * Sets how many failed logins a connection may make before it is closed,
     * so that guessing has to pay for a new connection each time. This is apart
     * from {@code maxAuthFailures}, which locks out an address across
     * connections and is off unless set. The default is 5.
     *
     * @param maxLoginAttempts the limit, or 0 for none
     * @return this
     */
    public Pop3Listener maxLoginAttempts(int maxLoginAttempts) {
        this.maxLoginAttempts = maxLoginAttempts;
        return this;
    }

    /**
     * Returns the EXPIRE value advertised in CAPA (RFC 2449 section 6.5).
     * A value of 0 means messages may be expired immediately, a positive
     * value is the minimum retention in days, and -1 means the capability
     * is not advertised. Use {@code Integer.MAX_VALUE} for NEVER.
     *
     * @return the expire days, or -1 if not advertised
     */
    public int getExpireDays() {
        return expireDays;
    }

    /**
     * Sets the EXPIRE capability value.
     *
     * @param days retention days (0+), {@code Integer.MAX_VALUE} for
     *             NEVER, or -1 to suppress the capability
     * @return this
     */
    public Pop3Listener expireDays(int days) {
        this.expireDays = days;
        return this;
    }

    /**
     * Starts this endpoint, setting default port if not specified.
     */
    @Override
    public void start() {
        super.start();
        if (port <= 0) {
            port = secure ? POP3S_DEFAULT_PORT : POP3_DEFAULT_PORT;
        }

        if (isMetricsEnabled()) {
            metrics = new Pop3ServerMetrics(getTelemetryConfig());
        }
    }

    /**
     * Returns the metrics for this endpoint, or null if telemetry is
     * not enabled.
     *
     * @return the POP3 server metrics
     */
    public Pop3ServerMetrics getMetrics() {
        return metrics;
    }

    /**
     * Stops this endpoint.
     */
    @Override
    public void stop() {
        super.stop();
    }

    /**
     * Sets the owning server. Called by {@link org.bluezoo.gumdrop.pop3.server.Pop3Server} during
     * wiring.
     *
     * @param server the owning server
     * @return this
     */
    public Pop3Listener server(org.bluezoo.gumdrop.pop3.server.Pop3Server server) {
        this.server = server;
        return this;
    }

    /**
     * Returns the owning server, or null if used standalone.
     *
     * @return the owning server
     */
    public org.bluezoo.gumdrop.pop3.server.Pop3Server getServer() {
        return server;
    }

    public org.bluezoo.gumdrop.pop3.server.Pop3ServerSessionProvider getSessionProvider() {
        return sessionProvider;
    }

    public Pop3Listener sessionProvider(
            org.bluezoo.gumdrop.pop3.server.Pop3ServerSessionProvider sessionProvider) {
        this.sessionProvider = sessionProvider;
        return this;
    }

    /**
     * Opens the application handler pipeline for a new connection.
     *
     * @return the handler, or {@code null} for default protocol behaviour
     */
    public org.bluezoo.gumdrop.pop3.server.ClientConnected openApplicationSession() {
        if (sessionProvider != null) {
            try {
                return sessionProvider.openSession(this);
            } catch (Exception e) {
                events().warn("warn.failed_create_handler_from_session_provider").thrown(e).emit();
            }
        }
        org.bluezoo.gumdrop.pop3.server.Pop3Server srv = getServer();
        if (srv != null) {
            try {
                return srv.openSession(this);
            } catch (Exception e) {
                events().warn("warn.failed_create_handler_from_server").thrown(e).emit();
            }
        }
        return null;
    }

    /**
     * Creates a new Pop3ProtocolHandler for a newly accepted
     * connection.
     *
     * @return a new POP3 endpoint handler
     */
    @Override
    protected ProtocolHandler createHandler() {
        return new Pop3ProtocolHandler(this);
    }

    /**
     * Checks if SSL/TLS context is available for STARTTLS.
     * RFC 2595 section 4 — STLS command availability.
     *
     * @return true if STARTTLS is supported, false otherwise
     */
    protected boolean isSTARTTLSAvailable() {
        return isTLSConfigured();
    }

}
