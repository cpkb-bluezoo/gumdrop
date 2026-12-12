/*
 * ImapClient.java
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

package org.bluezoo.gumdrop.imap.client;

import org.bluezoo.gumdrop.tls.KeystoreFormat;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.logging.Logger;

import javax.net.ssl.X509TrustManager;

import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.client.ClientConnect;
import org.bluezoo.gumdrop.client.ClientDial;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.tls.ServerCredentials;

/**
 * High-level IMAP4rev2 client facade (RFC 9051).
 *
 * <p>This class provides a simple, concrete API for connecting to IMAP
 * servers. It internally creates a {@link TcpTransportFactory},
 * {@link ClientEndpoint}, and {@link ImapClientProtocolHandler}, wiring
 * them together and forwarding lifecycle events to the caller's
 * {@link RemoteGreeting} handler.
 *
 * <p>Supports plaintext (port 143) with STARTTLS upgrade
 * (RFC 9051 section 6.2.1) and implicit TLS/IMAPS (port 993,
 * RFC 8314 section 3.3).
 *
 * <h4>Plaintext with STARTTLS</h4>
 * <pre>{@code
 * ImapClient client = new ImapClient("imap.example.com", 143)
 *         .tls(tlsConfig);
 * client.connect(gumdrop, new RemoteGreeting() {
 *     public void handleGreeting(ClientNotAuthenticatedState auth,
 *                                String greeting,
 *                                List<String> preAuthCapabilities) {
 *         auth.starttls(starttlsHandler);
 *     }
 *     // ...
 * });
 * }</pre>
 *
 * <h4>Implicit TLS (IMAPS)</h4>
 * <pre>{@code
 * ImapClient client = new ImapClient("imap.example.com", 993)
 *         .secure(true)
 *         .tls(tlsConfig);
 * client.connect(gumdrop, greetingHandler);
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see RemoteGreeting
 * @see ImapClientProtocolHandler
 */
public class ImapClient {

    private static final Logger LOGGER =
            Logger.getLogger(ImapClient.class.getName());

    private final ClientDial dial = ClientDial.withDefaultPort(993);
    private final TlsConfig tls = new TlsConfig();
    private boolean secure;
    private boolean allowCleartextAuth;
    private long commandTimeoutMs = -1;

    private MailboxEventListener mailboxEventListener;

    private TcpTransportFactory transportFactory;
    private ClientEndpoint clientEndpoint;
    private ImapClientProtocolHandler endpointHandler;

    /**
     * Creates a client for fluent configuration before {@link #connect(Gumdrop, RemoteGreeting)}.
     */
    public ImapClient() {
    }

    /**
     * Creates an IMAP client for the given hostname and port.
     *
     * <p>Uses the next available worker loop from the global
     * {@link Gumdrop} instance. DNS resolution is deferred until
     * {@link #connect} is called.
     *
     * @param host the remote hostname or IP address
     * @param port the remote port
     */
    public ImapClient(String host, int port) {
        this(null, host, port);
    }

    /**
     * Creates an IMAP client with an explicit selector loop.
     *
     * <p>DNS resolution is deferred until {@link #connect} is called.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop
     *                     worker
     * @param host the remote hostname or IP address
     * @param port the remote port
     */
    public ImapClient(SelectorLoop selectorLoop, String host,
                      int port) {
        dial.selectorLoop(selectorLoop).host(host).port(port);
    }

    /**
     * Creates an IMAP client for the given address and port.
     *
     * @param host the remote host address
     * @param port the remote port
     */
    public ImapClient(InetAddress host, int port) {
        this(null, host, port);
    }

    /**
     * Creates an IMAP client with an explicit selector loop and address.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop
     *                     worker
     * @param host the remote host address
     * @param port the remote port
     */
    public ImapClient(SelectorLoop selectorLoop, InetAddress host,
                      int port) {
        dial.selectorLoop(selectorLoop).host(host).port(port);
    }

    /**
     * Creates an IMAP client for a UNIX domain socket, mirroring
     * {@link org.bluezoo.gumdrop.TcpListener#path(java.nio.file.Path)} on the server side.
     *
     * <p>Uses the next available worker loop from the global {@link
     * Gumdrop} instance.
     *
     * @param socketPath the UNIX domain socket path
     */
    public ImapClient(String socketPath) {
        this(null, socketPath);
    }

    /**
     * Creates an IMAP client for a UNIX domain socket with an
     * explicit selector loop.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop worker
     * @param socketPath the UNIX domain socket path
     */
    public ImapClient(SelectorLoop selectorLoop, String socketPath) {
        dial.selectorLoop(selectorLoop).socketPath(socketPath);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Configuration (before connect)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Sets the listener for unsolicited mailbox events.
     *
     * <p>Can be called before or after {@link #connect}. If called after,
     * the listener is set on the existing protocol handler.
     *
     * @param listener the event listener, or null to clear
     */
    public void setMailboxEventListener(MailboxEventListener listener) {
        this.mailboxEventListener = listener;
        if (endpointHandler != null) {
            endpointHandler.setMailboxEventListener(listener);
        }
    }


    /**
     * Allows a password to be sent, and a server's PREAUTH greeting to be
     * trusted, on a connection that is not encrypted. By default both are
     * refused, since anyone able to hide STARTTLS from the server's
     * capabilities could otherwise read the password or pose as the server.
     * SCRAM does not send the password, and is allowed either way.
     *
     * @param allow true to allow it
     * @return this client
     */
    public ImapClient allowCleartextAuth(boolean allow) {
        this.allowCleartextAuth = allow;
        return this;
    }

    /**
     * Sets how long a command may go without any reply before the
     * connection is given up (the default is five minutes). IDLE, and the
     * wait for the application's data in an APPEND, are not timed.
     *
     * @param millis the time in milliseconds; 0 or less for no limit
     * @return this client
     */
    public ImapClient commandTimeout(long millis) {
        this.commandTimeoutMs = millis;
        return this;
    }

    /** @return this client */
    public ImapClient secure(boolean secure) {
        this.secure = secure;
        return this;
    }

    /**
     * Sets this client's TLS settings (certificates, trust, ECH and so on). The
     * settings are copied, so later changes to {@code source} are not seen.
     * Whether TLS is used at all is decided by {@link #secure(boolean)}.
     *
     * @param source the TLS configuration
     * @return this client
     */
    public ImapClient tls(TlsConfig source) {
        tls.copyFrom(source);
        return this;
    }


    public ImapClient host(String host) {
        dial.host(host);
        return this;
    }

    public ImapClient host(InetAddress hostAddress) {
        dial.host(hostAddress);
        return this;
    }

    public ImapClient port(int port) {
        dial.port(port);
        return this;
    }

    public ImapClient socketPath(String socketPath) {
        dial.socketPath(socketPath);
        return this;
    }

    public ImapClient selectorLoop(SelectorLoop selectorLoop) {
        dial.selectorLoop(selectorLoop);
        return this;
    }

    public ImapClient dnsResolver(DnsResolver dnsResolver) {
        dial.dnsResolver(dnsResolver);
        return this;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Lifecycle
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Connects to the remote IMAP server.
     *
     * <p>Creates the transport factory, endpoint handler, and client
     * endpoint, then initiates the connection. Lifecycle events are
     * forwarded to the given handler.
     *
     * @param gumdrop the runtime this connection is made under
     * @param handler the handler to receive the server greeting and
     *                lifecycle events
     */
    public void connect(Gumdrop gumdrop, RemoteGreeting handler) {
        dial.requireTarget();
        transportFactory = new TcpTransportFactory();
        endpointHandler = new ImapClientProtocolHandler(handler);
        if (mailboxEventListener != null) {
            endpointHandler.setMailboxEventListener(mailboxEventListener);
        }
        endpointHandler.allowCleartextAuth(allowCleartextAuth);
        if (commandTimeoutMs != -1) {
            endpointHandler.setCommandTimeoutMs(commandTimeoutMs);
        }
        ClientConnect.discoverEch(gumdrop, secure, dial, tls, new ClientConnect.EchDiscoveryCallback() {
            @Override
            public void discovered(byte[] echConfigList) {
                try {
                    ClientConnect.prepareTls(secure, tls, transportFactory, echConfigList);
                    endpointHandler.setSecure(secure);
                    clientEndpoint = ClientConnect.openAndConnect(
                            gumdrop, dial, transportFactory, endpointHandler);
                } catch (IOException e) {
                    handler.onError(e);
                }
            }
        });
    }

    /**
     * Returns whether the connection is open.
     *
     * @return true if connected and open
     */
    public boolean isOpen() {
        return endpointHandler != null && endpointHandler.isOpen();
    }

    /**
     * Closes the connection.
     */
    public void close() {
        if (endpointHandler != null) {
            endpointHandler.close();
        }
        if (clientEndpoint != null) {
            clientEndpoint.close();
        }
    }
}
