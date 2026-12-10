/*
 * ClientEndpoint.java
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

package org.bluezoo.gumdrop;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.text.MessageFormat;
import java.util.ArrayList;
import org.bluezoo.gumdrop.util.PrivateAddresses;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.client.ClientDefaults;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.dns.client.ResolveCallback;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import java.util.ResourceBundle;
/**
 * Transport-agnostic convenience class for creating client connections.
 *
 * <p>Wraps a {@link TransportFactory} and provides:
 * <ul>
 * <li>Host and port configuration</li>
 * <li>Standalone mode (auto-obtains a SelectorLoop from Gumdrop)</li>
 * <li>Server-integration mode (uses a caller-supplied SelectorLoop)</li>
 * <li>Transport-agnostic {@code connect()} that works with
 *     {@link TcpTransportFactory} or
 *     {@link org.bluezoo.gumdrop.quic.QuicTransportFactory}</li>
 * </ul>
 *
 * <p>This class does not create protocol-specific subclasses. The protocol
 * handler is an
 * {@link ProtocolHandler} that receives a transport-agnostic
 * {@link Endpoint} in its {@link ProtocolHandler#connected} callback.
 *
 * <h4>Standalone Usage</h4>
 * <pre>{@code
 * TcpTransportFactory factory = new TcpTransportFactory();
 * factory.setSecure(true);
 * factory.start();
 *
 * ClientEndpoint client = new ClientEndpoint(factory, "smtp.example.com", 465);
 * client.connect(new SmtpClientProtocolHandler(callback));
 * }</pre>
 *
 * <h4>Server Integration</h4>
 * <pre>{@code
 * SelectorLoop myLoop = endpoint.getSelectorLoop();
 * ClientEndpoint client = new ClientEndpoint(factory, myLoop, "smtp.example.com", 587);
 * client.connect(new SmtpClientProtocolHandler(callback));
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see TransportFactory
 * @see ProtocolHandler
 */
public class ClientEndpoint {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.L10N");

    private static final Logger LOGGER =
            Logger.getLogger(ClientEndpoint.class.getName());

    private EventLogger events;
    private final TransportFactory factory;
    private final String hostname;
    private final int port;
    private final String path;
    private InetAddress host;
    private SelectorLoop selectorLoop;
    private Gumdrop gumdrop;
    private DnsResolver dnsResolver;
    private boolean blockPrivateAddresses;
    /** Remaining addresses to try if the current attempt fails to connect (RFC 8305). */
    private ConnectCandidates candidates;
    /**
     * Attempts that failed and were replaced by the next address, whose
     * endpoints have yet to report that they have closed. An endpoint
     * reports its connect error and then its close, one after the other
     * on its loop thread.
     */
    private int abandonedAttempts;

    /** Set once an attempt has connected; later errors are not retried. */
    private boolean established;

    // ── Constructors with explicit SelectorLoop (server integration) ──

    /**
     * Creates a client with a specific SelectorLoop for I/O.
     *
     * <p>Use this constructor for server integration where the client
     * should share a SelectorLoop with existing server connections.
     * DNS resolution is deferred until {@link #connect} is called.
     *
     * @param factory the transport factory (must already be started)
     * @param selectorLoop the SelectorLoop for connection I/O
     * @param host the target hostname or IP address
     * @param port the target port
     */
    public ClientEndpoint(TransportFactory factory,
                          SelectorLoop selectorLoop,
                          String host, int port) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (selectorLoop == null) {
            throw new NullPointerException("selectorLoop");
        }
        if (host == null) {
            throw new NullPointerException("host");
        }
        this.factory = factory;
        this.selectorLoop = selectorLoop;
        this.hostname = host;
        this.port = port;
        this.path = null;
    }

    /**
     * Creates a client with a specific SelectorLoop for I/O.
     *
     * @param factory the transport factory (must already be started)
     * @param selectorLoop the SelectorLoop for connection I/O
     * @param host the target host address
     * @param port the target port
     */
    public ClientEndpoint(TransportFactory factory,
                          SelectorLoop selectorLoop,
                          InetAddress host, int port) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (selectorLoop == null) {
            throw new NullPointerException("selectorLoop");
        }
        if (host == null) {
            throw new NullPointerException("host");
        }
        this.factory = factory;
        this.selectorLoop = selectorLoop;
        this.hostname = null;
        this.host = host;
        this.port = port;
        this.path = null;
    }

    /**
     * Creates a client for a UNIX domain socket with a specific
     * SelectorLoop for I/O, mirroring {@link TcpListener#path(java.nio.file.Path)} on the
     * server side. Requires a {@link TcpTransportFactory} -- there is no
     * QUIC/UDP equivalent of a filesystem socket.
     *
     * <p>Use this constructor for server integration where the client
     * should share a SelectorLoop with existing server connections.
     *
     * @param factory the transport factory (must already be started)
     * @param selectorLoop the SelectorLoop for connection I/O
     * @param path the UNIX domain socket path
     */
    public ClientEndpoint(TransportFactory factory,
                          SelectorLoop selectorLoop,
                          String path) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (selectorLoop == null) {
            throw new NullPointerException("selectorLoop");
        }
        if (path == null) {
            throw new NullPointerException("path");
        }
        this.factory = factory;
        this.selectorLoop = selectorLoop;
        this.hostname = null;
        this.port = -1;
        this.path = path;
    }

    // ── Constructors without SelectorLoop (standalone usage) ──

    /**
     * Creates a client without a SelectorLoop.
     *
     * <p>A SelectorLoop will be obtained automatically from the Gumdrop
     * infrastructure when {@link #connect} is called. DNS resolution is
     * deferred until {@link #connect} is called.
     *
     * @param factory the transport factory (must already be started)
     * @param host the target hostname or IP address
     * @param port the target port
     */
    public ClientEndpoint(TransportFactory factory,
                          String host, int port) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (host == null) {
            throw new NullPointerException("host");
        }
        this.factory = factory;
        this.selectorLoop = null;
        this.hostname = host;
        this.port = port;
        this.path = null;
    }

    /**
     * Creates a client without a SelectorLoop.
     *
     * @param factory the transport factory (must already be started)
     * @param host the target host address
     * @param port the target port
     */
    public ClientEndpoint(TransportFactory factory,
                          InetAddress host, int port) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (host == null) {
            throw new NullPointerException("host");
        }
        this.factory = factory;
        this.selectorLoop = null;
        this.hostname = null;
        this.host = host;
        this.port = port;
        this.path = null;
    }

    /**
     * Creates a client for a UNIX domain socket without a SelectorLoop,
     * mirroring {@link TcpListener#path(java.nio.file.Path)} on the server side. Requires a
     * {@link TcpTransportFactory} -- there is no QUIC/UDP equivalent of a
     * filesystem socket.
     *
     * <p>A SelectorLoop will be obtained automatically from the Gumdrop
     * infrastructure when {@link #connect} is called.
     *
     * @param factory the transport factory (must already be started)
     * @param path the UNIX domain socket path
     */
    public ClientEndpoint(TransportFactory factory, String path) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (path == null) {
            throw new NullPointerException("path");
        }
        this.factory = factory;
        this.selectorLoop = null;
        this.hostname = null;
        this.port = -1;
        this.path = path;
    }

    // ── Properties ──

    /**
     * Returns the transport factory.
     *
     * @return the factory
     */
    public TransportFactory getFactory() {
        return factory;
    }

    /**
     * Returns the target host address.
     *
     * @return the host
     */
    public InetAddress getHost() {
        return host;
    }

    /**
     * Returns the target port, or -1 if this client targets a UNIX
     * domain socket ({@link #getPath} instead).
     *
     * @return the port, or -1
     */
    public int getPort() {
        return port;
    }

    /**
     * Returns the UNIX domain socket path, or null if this client
     * targets a host/port instead.
     *
     * @return the socket path, or null
     */
    public String getPath() {
        return path;
    }

    /**
     * Returns the SelectorLoop used for I/O.
     *
     * <p>May return null before {@link #connect} if the client was
     * created without an explicit SelectorLoop.
     *
     * @return the SelectorLoop, or null
     */
    public SelectorLoop getSelectorLoop() {
        return selectorLoop;
    }

    /**
     * Sets the DNS resolver used when this endpoint must resolve a hostname
     * at {@link #connect}. When unset, {@link DnsResolver#forLoop} is used.
     *
     * @param dnsResolver the resolver, or {@code null} for the default
     */
    public void setDnsResolver(DnsResolver dnsResolver) {
        this.dnsResolver = dnsResolver;
    }

    /**
     * Refuses to connect to an address that is not on the public internet
     * (see {@link PrivateAddresses}), whether it was given or a host name
     * resolved to it. Use this when someone else chooses the destination.
     * Off by default.
     *
     * @param block whether to refuse such addresses
     */
    public void setBlockPrivateAddresses(boolean block) {
        this.blockPrivateAddresses = block;
    }

    /**
     * Returns the configured DNS resolver, or {@code null} if the default
     * will be chosen at connect time.
     */
    public DnsResolver getDnsResolver() {
        return dnsResolver;
    }

    // ── Connection ──

    /**
     * Initiates an asynchronous connection to the remote host.
     *
     * <p>The handler's {@link ProtocolHandler#connected(Endpoint)} callback
     * is invoked when the connection is ready for protocol traffic.
     * {@link ProtocolHandler#error(Exception)} is called if the
     * connection fails.
     *
     * <p>If no SelectorLoop was provided at construction time, one is
     * obtained from {@code gumdrop} automatically.
     *
     * <p>When the host name resolves to several addresses they are tried in
     * turn (RFC 8305 section 4: families alternate, starting with the first
     * address's family) and a connection failure moves on to the next
     * address; the handler's {@code error} is called only once every
     * address has failed. Attempts are sequential, so an unreachable
     * address that silently drops packets delays the fallback until the
     * attempt fails; there is no parallel connection racing.
     *
     * <p>This method registers the client with Gumdrop for lifecycle
     * tracking. The client is automatically deregistered when the
     * connection terminates (disconnect or error), or when
     * {@link #close()} is called. When no clients, services, or
     * listeners remain, Gumdrop shuts down automatically.
     *
     * <p>The transport used depends on the factory:
     * <ul>
     * <li>{@link TcpTransportFactory} -- TCP connection (with optional
     *     TLS)</li>
     * <li>{@link org.bluezoo.gumdrop.quic.QuicTransportFactory} --
     *     QUIC connection with auto-opened initial stream</li>
     * </ul>
     *
     * @param gumdrop the runtime this connection is made under
     * @param handler the protocol handler
     * @throws IOException if the connection cannot be initiated
     */
    public void connect(Gumdrop gumdrop, final ProtocolHandler handler) throws IOException {
        if (gumdrop == null) {
            throw new NullPointerException("gumdrop");
        }
        if (handler == null) {
            throw new NullPointerException("handler");
        }

        factory.checkRuntime(gumdrop);
        this.gumdrop = gumdrop;
        this.events = gumdrop.getTelemetryConfig().getLogger(ClientEndpoint.class, L10N);
        if (selectorLoop == null) {
            // Ensuring the infrastructure is started, obtaining a loop,
            // and registering this client as a reason to keep it running
            // must happen as one operation with respect to a concurrent
            // disconnect's auto-shutdown decision elsewhere (issue #426);
            // see Gumdrop#startForClient.
            selectorLoop = gumdrop.startForClient(this);
        } else {
            // Server integration mode: the caller already supplied a
            // SelectorLoop, so there is nothing to start -- just register
            // for auto-shutdown bookkeeping.
            gumdrop.addClient(this);
        }

        final ProtocolHandler wrapped = wrapHandler(handler);

        if (hostname != null && host == null) {
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events.info("info.client_endpoint_resolving").attr("host", hostname).emit();
            }
            DnsResolver resolver = dnsResolver != null
                    ? dnsResolver
                    : ClientDefaults.dnsResolver(selectorLoop, null);
            resolver.resolve(hostname, new ResolveCallback() {
                @Override
                public void onResolved(List<InetAddress> addresses) {
                    if (Boolean.getBoolean("gumdrop.dns.debug")) {
                        events.info("info.client_endpoint_resolved")
                                .attr("address", String.valueOf(addresses.get(0))).emit();
                    }
                    List<InetAddress> allowed = new ArrayList<InetAddress>();
                    for (int i = 0; i < addresses.size(); i++) {
                        if (!isBlocked(addresses.get(i))) {
                            allowed.add(addresses.get(i));
                        }
                    }
                    if (allowed.isEmpty()) {
                        wrapped.error(blocked(addresses.get(0)));
                        return;
                    }
                    candidates = new ConnectCandidates(allowed);
                    connectNextCandidate(wrapped);
                }

                @Override
                public void onError(String error) {
                    if (Boolean.getBoolean("gumdrop.dns.debug")) {
                        events.info("info.client_endpoint_resolve_error").attr("error", error).emit();
                    }
                    wrapped.error(new UnknownHostException(
                            hostname + ": " + error));
                }
            });
        } else {
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events.info("info.client_endpoint_already_resolved").emit();
            }
            try {
                doConnect(wrapped);
            } catch (IOException e) {
                deregister();
                throw e;
            }
        }
    }

    /**
     * Closes this client endpoint, deregistering it from Gumdrop's
     * lifecycle tracking.
     *
     * <p>This method is idempotent. It does not close the underlying
     * transport connection; use the protocol handler or client facade's
     * {@code close()} method for that.
     */
    public void close() {
        deregister();
    }

    private boolean isBlocked(InetAddress address) {
        return blockPrivateAddresses && PrivateAddresses.isPrivate(address);
    }

    private static IOException blocked(InetAddress address) {
        return new IOException("SSRF protection: connection to "
                + address.getHostAddress() + " is not permitted");
    }

    private void doConnect(ProtocolHandler handler) throws IOException {
        if (path == null && isBlocked(host)) {
            throw blocked(host);
        }
        if (path != null) {
            // UNIX domain socket -- QUIC has no filesystem-socket
            // equivalent, so only TcpTransportFactory applies here.
            if (!(factory instanceof TcpTransportFactory)) {
                throw new UnsupportedOperationException(
                        "Transport factory " + factory.getClass().getName()
                        + " does not support UNIX domain socket connections");
            }
            ((TcpTransportFactory) factory).connect(gumdrop, path, handler, selectorLoop);
        } else if (factory instanceof TcpTransportFactory) {
            ((TcpTransportFactory) factory).connect(
                    gumdrop, host, port, hostname, handler, selectorLoop);
        } else if (factory instanceof org.bluezoo.gumdrop.quic.QuicTransportFactory) {
            ((org.bluezoo.gumdrop.quic.QuicTransportFactory) factory).connect(
                    host, port, handler, selectorLoop, null);
        } else {
            throw new UnsupportedOperationException(
                    "Transport factory " + factory.getClass().getName()
                    + " does not support client connections");
        }

        if (LOGGER.isLoggable(Level.FINE)) {
            String target = path != null ? path : host.getHostAddress() + ":" + port;
            LOGGER.fine(MessageFormat.format(L10N.getString("log.connecting_to_0_via_1"), target, factory.getDescription()));
        }
    }

    /**
     * Wraps a protocol handler to intercept terminal events
     * ({@code disconnected} and {@code error}) and automatically
     * deregister this client from Gumdrop's lifecycle tracking.
     */
    private ProtocolHandler wrapHandler(final ProtocolHandler handler) {
        return new ProtocolHandler() {
            @Override
            public void receive(ByteBuffer data) {
                handler.receive(data);
            }

            @Override
            public void connected(Endpoint endpoint) {
                established = true;
                handler.connected(endpoint);
            }

            @Override
            public void securityEstablished(SecurityInfo info) {
                handler.securityEstablished(info);
            }

            @Override
            public void disconnected() {
                if (abandonedAttempts > 0) {
                    // The close of an attempt that failed and was
                    // replaced by the next address. The connection the
                    // handler is waiting for has not gone away, and this
                    // client must stay registered while it is attempted.
                    abandonedAttempts--;
                    return;
                }
                handler.disconnected();
                deregister();
            }

            @Override
            public void error(Exception cause) {
                if (!established && candidates != null && candidates.hasNext()) {
                    // The attempt failed before connecting and the host has
                    // another address: try it instead of failing (RFC 8305).
                    logFallback(cause);
                    abandonedAttempts++;
                    connectNextCandidate(this);
                    return;
                }
                handler.error(cause);
                deregister();
            }
        };
    }

    /**
     * Connects to the next resolved address. Addresses that fail
     * synchronously are skipped; failure of an asynchronous attempt reaches
     * the wrapped handler's {@code error}, which calls this again. The error
     * is surfaced to the handler only when no address remains.
     */
    private void connectNextCandidate(ProtocolHandler wrapped) {
        IOException last = null;
        while (candidates.hasNext()) {
            host = candidates.next();
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events.info("info.client_endpoint_resolved").attr("address", String.valueOf(host)).emit();
            }
            try {
                doConnect(wrapped);
                return;
            } catch (IOException e) {
                logFallback(e);
                last = e;
            }
        }
        wrapped.error(last);
    }

    private void logFallback(Exception cause) {
        if (Boolean.getBoolean("gumdrop.dns.debug")) {
            events.info("info.client_endpoint_connect_failed").attr("cause", String.valueOf(cause)).emit();
        }
    }

    // Called from the connection's loop and, through close(), from any
    // thread: only one of them gets the runtime to deregister from
    private void deregister() {
        Gumdrop registered;
        synchronized (this) {
            registered = gumdrop;
            gumdrop = null;
        }
        if (registered != null) {
            registered.removeClient(this);
        }
    }

}
