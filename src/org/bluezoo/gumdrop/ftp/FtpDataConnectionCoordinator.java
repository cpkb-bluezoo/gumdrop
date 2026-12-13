/*
 * FtpDataConnectionCoordinator.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.ftp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.Queue;
import java.util.ResourceBundle;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.AcceptSelectorLoop;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.NullSecurityInfo;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.StorageExecutor;
import org.bluezoo.gumdrop.util.AsyncFile;
import org.bluezoo.gumdrop.util.ByteBufferPool;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.TransportFactory;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * Coordinates FTP data connections as specified in RFC 959 sections 3.2-3.3.
 *
 * <p>RFC 959 section 3.2 defines two data connection models:
 * <ul>
 * <li><strong>Active Mode (PORT/EPRT)</strong>: Server connects to the client's
 *     specified address/port (RFC 959 section 3.2, RFC 2428 section 2)</li>
 * <li><strong>Passive Mode (PASV/EPSV)</strong>: Server opens a listening port,
 *     client connects to it (RFC 959 section 4.1.2, RFC 2428 section 3)</li>
 * </ul>
 *
 * <p>RFC 959 section 3.3 specifies that data connections are opened and closed
 * for each transfer, and the server closes the connection to signal EOF in
 * stream mode (section 3.4.1).
 *
 * <p>RFC 4217 section 7 adds TLS protection for data connections (PROT P/C).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FtpDataConnectionCoordinator {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.ftp.L10N");
    
    private static final Logger LOGGER = Logger.getLogger(FtpDataConnectionCoordinator.class.getName());

    private EventLogger events() {
        FtpListener listener = controlConnection.getServer();
        TelemetryConfig telemetry = listener != null ? listener.getTelemetryConfig() : null;
        return (telemetry != null ? telemetry : new TelemetryConfig()).getLogger(FtpDataConnectionCoordinator.class, FtpProtocolHandler.L10N);
    }
    
    /** Buffer size for file transfers (32KB for optimal performance) */
    private static final int TRANSFER_BUFFER_SIZE = 32 * 1024;
    
    /** Progress notification interval (every 64KB transferred) */
    private static final long PROGRESS_NOTIFY_INTERVAL = 64 * 1024;
    
    /**
     * Data connection modes per RFC 959 section 3.2.
     */
    public enum DataConnectionMode {
        /** No data connection established */
        NONE,
        /** Passive mode - server listens, client connects. RFC 959 PASV / RFC 2428 EPSV. */
        PASSIVE,
        /** Active mode - server connects to client. RFC 959 PORT / RFC 2428 EPRT. */
        ACTIVE
    }
    
    /**
     * Data transfer types
     */
    public enum TransferType {
        UPLOAD,           // STOR, APPE, STOU
        DOWNLOAD,         // RETR
        LISTING,          // LIST (full ls -l format)
        NAME_LIST,        // NLST (file names only, RFC 959 section 4.1.3)
        MACHINE_LISTING   // MLSD (machine-readable, RFC 3659 section 7)
    }
    
    /**
     * Represents a pending data transfer operation
     */
    public static class PendingTransfer {
        private final TransferType type;
        private final String path;
        private final boolean append; // For STOR vs APPE
        private final long restartOffset; // For REST command
        private final FtpConnectionHandler handler;
        private final FtpConnectionMetadata metadata;
        
        public PendingTransfer(TransferType type, String path, boolean append, 
                             long restartOffset, FtpConnectionHandler handler, 
                             FtpConnectionMetadata metadata) {
            this.type = type;
            this.path = path;
            this.append = append;
            this.restartOffset = restartOffset;
            this.handler = handler;
            this.metadata = metadata;
        }
        
        public TransferType getType() { return type; }
        public String getPath() { return path; }
        public boolean isAppend() { return append; }
        public long getRestartOffset() { return restartOffset; }
        public FtpConnectionHandler getHandler() { return handler; }
        public FtpConnectionMetadata getMetadata() { return metadata; }
    }
    
    private final FtpControlConnection controlConnection;
    private FtpDataTransport transport = new SocketFtpDataTransport();
    private DataConnectionMode mode = DataConnectionMode.NONE;
    
    // Passive mode state
    private FtpDataServer passiveConnector;
    private int passivePort = -1;
    private final BlockingQueue<FtpDataConnection> incomingDataConnections;
    
    // Active mode state  
    private String activeHost;
    private int activePort;
    
    // Transfer state
    private PendingTransfer pendingTransfer;
    private FtpDataConnection activeDataConnection;
    private long transferStartTime;
    private long totalBytesTransferred;

    // Async data-connection acquisition state (guarded by 'this'). When a
    // transfer is requested in passive mode before the client's data
    // connection has arrived, the continuation is parked here rather than
    // blocking the selector-loop thread, and a timeout timer is armed on the
    // control endpoint so a client that never connects cannot stall the loop.
    private DataConnectionReady waitingContinuation;
    private TransferCallback waitingCallback;
    private Endpoint waitingControlEndpoint;
    private TimerHandle connectionTimeout;

    /**
     * How long the server waits for the client to open the data connection
     * before failing the transfer. RFC 959 mandates no fixed value; 30s
     * matches the previous (blocking) behaviour.
     */
    private static final long DATA_CONNECTION_TIMEOUT_MS = 30_000L;
    
    // TLS protection state (RFC 4217)
    private boolean dataProtection = false;

    // RFC 4217 section 10: control connection client address for verification
    private InetAddress controlClientAddress;

    // Upload-only: data endpoint registered while the async file open runs.
    private UploadStagingHandler uploadStagingHandler;
    private Endpoint pendingUploadDataEndpoint;
    
    public FtpDataConnectionCoordinator(FtpControlConnection controlConnection) {
        this.controlConnection = controlConnection;
        this.incomingDataConnections = new LinkedBlockingQueue<>();
    }
    
    /**
     * Sets whether data connections should be TLS-protected (RFC 4217 PROT P).
     * 
     * @param protect true to enable TLS protection for data connections
     */
    public void setDataProtection(boolean protect) {
        this.dataProtection = protect;
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(FtpProtocolHandler.L10N.getString(protect ? "debug.data_protection_enabled" : "debug.data_protection_disabled"));
        }
    }
    
    /**
     * Returns whether data connections are TLS-protected.
     * 
     * @return true if PROT P is active
     */
    public boolean isDataProtectionEnabled() {
        return dataProtection;
    }
    
    /**
     * Configures passive mode data connection (RFC 959 section 4.1.2 PASV).
     * Creates a server socket that the client can connect to.
     *
     * @param port the port to listen on (0 for system-assigned)
     * @return the actual port being used
     * @throws IOException if passive mode setup fails
     */
    public synchronized int setupPassiveMode(int port) throws IOException {
        cleanup(); // Clean up any existing setup

        FtpDataServer connector =
                new FtpDataServer(controlConnection, port, this);
        connector.notifyBound(transport.listenPassive(
                controlConnection.getServer(), port, connector));
        passiveConnector = connector;
        passivePort = connector.getActualPort();

        mode = DataConnectionMode.PASSIVE;
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(FtpProtocolHandler.L10N.getString("debug.passive_mode_enabled_port"), passivePort));
        }
        
        return passivePort;
    }

    /**
     * Configures active mode data connection (RFC 959 section 4.1.2 PORT).
     * Stores the client's address for a later outbound connection.
     *
     * <p>RFC 4217 section 10: unless {@link FtpListener#isAllowActiveModeBounce()}
     * is enabled, the data address must match the control connection client IP.
     *
     * @param host client's host address
     * @param port client's port number
     * @return true if active mode was configured, false if rejected
     */
    public synchronized boolean setupActiveMode(String host, int port) {
        try {
            InetAddress dataAddress = InetAddress.getByName(host);
            if (!isActiveDataAddressAllowed(dataAddress)) {
                events().warn("warn.active_mode_address_mismatch")
                        .attr("data_address", String.valueOf(dataAddress))
                        .attr("control_client_address", String.valueOf(controlClientAddress)).emit();
                return false;
            }
        } catch (UnknownHostException e) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(FtpProtocolHandler.L10N.getString("warn.active_mode_unknown_host"), host));
            }
            return false;
        }

        cleanup(); // Clean up any existing setup
        
        this.activeHost = host;
        this.activePort = port;
        this.mode = DataConnectionMode.ACTIVE;
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(FtpProtocolHandler.L10N.getString("debug.active_mode_configured"), host, port));
        }
        return true;
    }

    /**
     * RFC 4217 section 10: active-mode data address must match the control
     * client's IP unless the listener explicitly allows FTP bounce.
     */
    private boolean isActiveDataAddressAllowed(InetAddress dataAddress) {
        FtpListener server = controlConnection.getServer();
        if (server != null && server.isAllowActiveModeBounce()) {
            return true;
        }
        if (controlClientAddress == null) {
            return false;
        }
        return controlClientAddress.equals(dataAddress);
    }
    
    /**
     * Sets the control connection client address for RFC 4217 section 10
     * data connection security verification.
     *
     * @param address the client address from the control connection
     */
    public void setControlClientAddress(InetAddress address) {
        this.controlClientAddress = address;
    }

    /**
     * Test seam: substitutes the sockets, endpoints and file channels the
     * data transfers use (see {@link FtpDataTransport}).
     */
    void setTransport(FtpDataTransport transport) {
        this.transport = transport;
    }

    /** Whether a passive-mode data listener is currently open. */
    boolean isPassiveListening() {
        return passiveConnector != null;
    }

    /** The MLSD facts selected with OPTS MLST, or null for all. */
    private Set<String> mlstFacts;

    /**
     * Sets the facts MLSD listings carry (RFC 3659 section 7.9).
     *
     * @param facts lower-case fact names, or null for all
     */
    void setMlstFacts(Set<String> facts) {
        this.mlstFacts = facts;
    }

    /**
     * Whether a connection to the passive listener is from the host of the
     * control connection. Fails closed: with no control address known,
     * nothing is.
     */
    boolean isFromControlClient(SocketChannel sc) {
        try {
            if (controlClientAddress == null) {
                return false;
            }
            return controlClientAddress.equals(
                    ((InetSocketAddress) sc.getRemoteAddress()).getAddress());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Called by FtpDataServer when a client connects in passive mode.
     * Per RFC 4217 section 10, the data connection source IP is verified
     * against the control connection client IP to prevent hijacking.
     *
     * @param dataConnection the established data connection
     */
    public void acceptDataConnection(FtpDataConnection dataConnection) {
        try {
            // RFC 4217 section 10: verify data connection IP matches control
            // (FtpDataServer has already refused a stranger, leaving the
            // listener for the client; this is the second line)
            if (!isFromControlClient(dataConnection.getChannel())) {
                events().warn("warn.data_connection_address_mismatch")
                        .attr("control_client_address", String.valueOf(controlClientAddress)).emit();
                dataConnection.close();
                return;
            }
        } catch (Exception e) {
            events().warn("warn.err_accepting_data_connection").thrown(e).emit();
            try {
                dataConnection.close();
            } catch (Exception closeEx) {
                // Ignore close errors
            }
            return;
        }

        // This runs on the accept-selector thread. If a transfer is already
        // waiting for its data connection, hand the connection to it on the
        // control connection's loop thread; otherwise queue it (the connection
        // arrived before the transfer command, which is legal). The poll in
        // acquireDataConnection() and this hand-off are mutually exclusive on
        // 'this', so there is no lost-wakeup race.
        Endpoint controlEndpoint;
        TransferCallback callback;
        DataConnectionReady continuation;
        synchronized (this) {
            if (waitingContinuation == null) {
                incomingDataConnections.offer(dataConnection);
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(FtpProtocolHandler.L10N.getString("debug.data_connection_queued"));
                }
                return;
            }
            controlEndpoint = waitingControlEndpoint;
            callback = waitingCallback;
            continuation = waitingContinuation;
            waitingControlEndpoint = null;
            waitingCallback = null;
            waitingContinuation = null;
        }

        final Endpoint ep = controlEndpoint;
        final TransferCallback cb = callback;
        final DataConnectionReady cont = continuation;
        ep.execute(new Runnable() {
            @Override
            public void run() {
                cancelConnectionTimeout();
                deliverDataConnection(ep, cb, cont, dataConnection);
            }
        });
    }
    
    /**
     * Aborts any active transfer.
     *
     * @return {@code true} if a data transfer was in progress when aborted
     */
    public synchronized boolean abortTransfer() {
        boolean wasTransferring = (activeDataConnection != null);
        if (wasTransferring) {
            try {
                activeDataConnection.close();
            } catch (Exception e) {
                events().warn("warn.err_closing_data_on_abort").thrown(e).emit();
            }
        }
        cleanup();
        return wasTransferring;
    }
    
    /**
     * Maps the control connection's local address to an IPv4 host suitable
     * for RFC 959 PASV (h1,h2,h3,h4,p1,p2). IPv6 locals such as {@code ::1}
     * must not be truncated to {@code 0.0.0.0}; loopback controls
     * advertise {@code 127.0.0.1} so same-host clients can connect.
     *
     * @param localAddress control socket local address
     * @param remoteAddress control socket remote address (may be null)
     * @return four-byte IPv4 address for the PASV tuple
     * @throws UnknownHostException if no IPv4 address can be derived
     */
    public static InetAddress ipv4AddressForPasv(InetAddress localAddress,
            InetAddress remoteAddress) throws UnknownHostException {
        if (localAddress == null) {
            throw new UnknownHostException("no local address");
        }
        byte[] raw = localAddress.getAddress();
        if (raw.length == 4) {
            if (localAddress.isAnyLocalAddress() || localAddress.isLoopbackAddress()) {
                return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            }
            return localAddress;
        }
        if (localAddress.isLoopbackAddress()) {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        }
        if (remoteAddress != null && remoteAddress.getAddress().length == 4
                && !remoteAddress.isAnyLocalAddress()) {
            return remoteAddress;
        }
        throw new UnknownHostException(
                "PASV requires an IPv4 address; use EPSV on IPv6 control connections");
    }

    /**
     * Generates PASV response string per RFC 959 section 4.1.2:
     * "227 Entering Passive Mode (h1,h2,h3,h4,p1,p2)".
     *
     * @param serverAddress the server's IP address (must be IPv4)
     * @return formatted PASV response
     */
    public String generatePassiveResponse(InetAddress serverAddress) {
        if (mode != DataConnectionMode.PASSIVE || passivePort == -1) {
            throw new IllegalStateException("Not in passive mode or port not established");
        }
        
        byte[] addressBytes = serverAddress.getAddress();
        if (addressBytes.length != 4) {
            throw new IllegalArgumentException("PASV host must be IPv4");
        }
        int p1 = (passivePort >> 8) & 0xFF;
        int p2 = passivePort & 0xFF;
        
        return String.format("227 Entering Passive Mode (%d,%d,%d,%d,%d,%d)",
            addressBytes[0] & 0xFF,
            addressBytes[1] & 0xFF,
            addressBytes[2] & 0xFF,  
            addressBytes[3] & 0xFF,
            p1, p2);
    }
    
    /**
     * Cleans up any active data connections and resets state.
     */
    public synchronized void cleanup() {
        // Close active data connection
        if (activeDataConnection != null) {
            try {
                activeDataConnection.close();
            } catch (Exception e) {
                LOGGER.log(Level.FINE, FtpProtocolHandler.L10N.getString("debug.err_closing_data_connection"), e);
            }
            activeDataConnection = null;
        }
        
        // Close passive connector
        if (passiveConnector != null) {
            try {
                passiveConnector.stop();
            } catch (Exception e) {
                LOGGER.log(Level.FINE, FtpProtocolHandler.L10N.getString("debug.err_stopping_passive_connector"), e);
            }
            passiveConnector = null;
        }
        
        // Clear queued connections
        FtpDataConnection conn;
        while ((conn = incomingDataConnections.poll()) != null) {
            try {
                conn.close();
            } catch (Exception e) {
                // Ignore close errors
            }
        }
        
        // Reset state
        mode = DataConnectionMode.NONE;
        passivePort = -1;
        activeHost = null;
        activePort = -1;
        pendingTransfer = null;
        totalBytesTransferred = 0;
        uploadStagingHandler = null;
        pendingUploadDataEndpoint = null;
    }
    
    /**
     * Gets current data connection mode.
     */
    public DataConnectionMode getMode() {
        return mode;
    }
    
    /**
     * Gets the passive port (if in passive mode).
     */
    public int getPassivePort() {
        return passivePort;
    }
    
    /**
     * Whether a transfer has been started and has not finished: the control
     * connection is quiet for its sake, and is not idle.
     */
    public synchronized boolean isTransferActive() {
        return pendingTransfer != null;
    }

    /**
     * Checks if a data connection is currently active.
     */
    public boolean hasActiveDataConnection() {
        return activeDataConnection != null;
    }

    // -- Event-driven data transfer --

    // Passes the outcome of a transfer on, and then stops counting the
    // control connection as busy for it: it is over, however it ended
    private TransferCallback untilFinished(final TransferCallback inner) {
        return new TransferCallback() {
            @Override
            public void transferComplete(long bytesTransferred) {
                finished();
                inner.transferComplete(bytesTransferred);
            }

            @Override
            public void transferFailed(IOException cause) {
                finished();
                inner.transferFailed(cause);
            }

            private void finished() {
                synchronized (FtpDataConnectionCoordinator.this) {
                    pendingTransfer = null;
                }
            }
        };
    }

    /**
     * Callback for asynchronous transfer completion.
     */
    public interface TransferCallback {
        void transferComplete(long bytesTransferred);
        void transferFailed(IOException cause);
    }

    /**
     * Continuation run (on the control connection's loop thread) once a data
     * connection is available. Implementations perform the post-connection
     * transfer setup that used to follow the blocking wait for the data
     * connection.
     */
    private interface DataConnectionReady {
        void ready(FtpDataConnection connection) throws IOException;
    }

    /**
     * Obtains the data connection <em>without blocking the selector loop</em>
     * and then runs {@code continuation} on the control loop once it is
     * available.
     *
     * <ul>
     * <li>Passive mode: if the client has already connected, the queued
     *     connection is used immediately; otherwise the continuation is parked
     *     and a timeout timer is armed. When the client connects,
     *     {@link #acceptDataConnection} resumes the continuation on the loop.
     *     Previously this blocked the loop thread for up to 30s in a
     *     {@code poll()} - a trivial denial of service.</li>
     * <li>Active mode: the outbound connect uses {@link TcpTransportFactory}
     *     on the control connection's {@link SelectorLoop}; the continuation
     *     resumes on the loop when TCP is established.</li>
     * </ul>
     *
     * @param controlEndpoint the control connection endpoint (for its loop and
     *        timer scheduling)
     * @param callback the transfer completion/failure callback
     * @param continuation the post-connection setup, run on the loop thread
     */
    private void acquireDataConnection(Endpoint controlEndpoint,
            TransferCallback callback, DataConnectionReady continuation) {
        switch (mode) {
            case PASSIVE: {
                FtpDataConnection existing;
                synchronized (this) {
                    existing = incomingDataConnections.poll();
                    if (existing == null) {
                        // Park until the client connects (or we time out).
                        waitingControlEndpoint = controlEndpoint;
                        waitingCallback = callback;
                        waitingContinuation = continuation;
                        connectionTimeout = controlEndpoint.scheduleTimer(
                                DATA_CONNECTION_TIMEOUT_MS,
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        onDataConnectionTimeout();
                                    }
                                });
                    }
                }
                if (existing != null) {
                    deliverDataConnection(controlEndpoint, callback,
                            continuation, existing);
                }
                break;
            }
            case ACTIVE:
                connectActiveModeAsync(controlEndpoint, callback, continuation);
                break;
            default:
                failTransfer(controlEndpoint, callback,
                        new IOException("No data connection mode configured"));
        }
    }

    /**
     * Runs the post-connection continuation on the loop thread, recording the
     * active data connection first so the existing transfer-setup code can find
     * it. On setup failure the transfer is cleaned up and reported as failed.
     */
    private void deliverDataConnection(Endpoint controlEndpoint,
            TransferCallback callback, DataConnectionReady continuation,
            FtpDataConnection connection) {
        activeDataConnection = connection;
        try {
            continuation.ready(connection);
        } catch (IOException e) {
            events().warn("warn.ftp_data_transfer_setup_failed").thrown(e).emit();
            cleanup();
            callback.transferFailed(e);
        }
    }

    /**
     * Opens the active-mode data connection asynchronously on the control
     * connection's selector loop, then resumes the transfer on that loop.
     */
    private void connectActiveModeAsync(final Endpoint controlEndpoint,
            final TransferCallback callback,
            final DataConnectionReady continuation) {
        final String host = activeHost;
        final int port = activePort;
        final InetAddress dataAddress;
        try {
            dataAddress = InetAddress.getByName(host);
            if (!isActiveDataAddressAllowed(dataAddress)) {
                failTransfer(controlEndpoint, callback, new IOException(
                        "Active mode data address does not match control client"));
                return;
            }
        } catch (UnknownHostException e) {
            failTransfer(controlEndpoint, callback, new IOException(
                    "Active mode data address is unknown: " + host, e));
            return;
        }
        FtpListener server = controlConnection.getServer();
        final Gumdrop gumdrop = (server != null) ? server.getGumdrop() : null;
        if (gumdrop == null) {
            failTransfer(controlEndpoint, callback, new IOException(
                    "Server not started; cannot open active data connection"));
            return;
        }
        final SelectorLoop loop = controlEndpoint.getSelectorLoop();
        if (loop == null) {
            failTransfer(controlEndpoint, callback, new IOException(
                    "No selector loop for active data connection"));
            return;
        }
        final FtpDataTransport.ActiveConnection[] outbound =
                new FtpDataTransport.ActiveConnection[1];
        final TimerHandle[] timeout = new TimerHandle[1];
        final boolean[] finished = new boolean[1];
        FtpDataTransport.ActiveConnectCallback connectCallback =
                new FtpDataTransport.ActiveConnectCallback() {
            @Override
            public void connected(SocketChannel sc) {
                if (finished[0]) {
                    return;
                }
                finished[0] = true;
                if (timeout[0] != null) {
                    timeout[0].cancel();
                    timeout[0] = null;
                }
                FtpDataConnection connection = new FtpDataConnection(sc,
                        FtpDataConnectionCoordinator.this);
                deliverDataConnection(controlEndpoint, callback,
                        continuation, connection);
            }

            @Override
            public void failed(Exception cause) {
                if (finished[0]) {
                    return;
                }
                finished[0] = true;
                if (timeout[0] != null) {
                    timeout[0].cancel();
                    timeout[0] = null;
                }
                cleanup();
                callback.transferFailed(cause instanceof IOException
                        ? (IOException) cause
                        : new IOException("Active data connection failed", cause));
            }
        };
        try {
            outbound[0] = transport.connectActive(gumdrop, dataAddress, port,
                    loop, connectCallback);
            timeout[0] = controlEndpoint.scheduleTimer(
                    DATA_CONNECTION_TIMEOUT_MS, new Runnable() {
                        @Override
                        public void run() {
                            if (finished[0]) {
                                return;
                            }
                            finished[0] = true;
                            if (outbound[0] != null) {
                                outbound[0].close();
                                outbound[0] = null;
                            }
                            cleanup();
                            callback.transferFailed(new IOException(
                                    "Active data connection timeout"));
                        }
                    });
        } catch (IOException e) {
            failTransfer(controlEndpoint, callback, e);
        }
    }

    /**
     * Fails a transfer on the control loop (used when acquisition cannot even
     * begin). Cleans up and notifies the callback.
     */
    private void failTransfer(final Endpoint controlEndpoint,
            final TransferCallback callback, final IOException error) {
        controlEndpoint.execute(new Runnable() {
            @Override
            public void run() {
                cleanup();
                callback.transferFailed(error);
            }
        });
    }

    /**
     * Fires (on the loop) when no data connection arrived within
     * {@link #DATA_CONNECTION_TIMEOUT_MS}. If the transfer is still waiting it
     * is failed; otherwise the connection already arrived and this is a no-op.
     */
    private void onDataConnectionTimeout() {
        Endpoint controlEndpoint;
        TransferCallback callback;
        synchronized (this) {
            if (waitingContinuation == null) {
                return; // connection already delivered
            }
            controlEndpoint = waitingControlEndpoint;
            callback = waitingCallback;
            waitingControlEndpoint = null;
            waitingCallback = null;
            waitingContinuation = null;
            connectionTimeout = null;
        }
        events().warn("warn.data_connection_timeout").emit();
        cleanup();
        callback.transferFailed(
                new IOException("Timeout waiting for client data connection"));
    }

    /**
     * Cancels the data-connection timeout timer, if armed.
     */
    private synchronized void cancelConnectionTimeout() {
        if (connectionTimeout != null) {
            connectionTimeout.cancel();
            connectionTimeout = null;
        }
    }

    /**
     * Starts an asynchronous download (RETR) using the endpoint
     * write-pacing API.  The file is read in chunks and sent via the
     * data endpoint; {@code onWriteReady} paces the output.
     *
     * @param controlEndpoint the control connection endpoint (for
     *        its SelectorLoop)
     * @param transfer the pending transfer details
     * @param callback completion callback
     * @throws IOException if setup fails
     */
    public synchronized void startAsyncDownload(
            Endpoint controlEndpoint,
            PendingTransfer transfer,
            TransferCallback outcome) throws IOException {
        final TransferCallback callback = untilFinished(outcome);

        if (mode == DataConnectionMode.NONE) {
            throw new IOException("No data connection mode configured");
        }

        this.pendingTransfer = transfer;
        this.transferStartTime = System.currentTimeMillis();
        this.totalBytesTransferred = 0;

        acquireDataConnection(controlEndpoint, callback,
                new DataConnectionReady() {
                    @Override
                    public void ready(FtpDataConnection connection)
                            throws IOException {
                        beginDownload(controlEndpoint, transfer, callback);
                    }
                });
    }

    private void beginDownload(final Endpoint controlEndpoint,
            final PendingTransfer transfer, final TransferCallback callback) {
        final FtpFileSystem fs = transfer.getHandler().getFileSystem(
                transfer.getMetadata());
        if (fs == null) {
            cleanup();
            callback.transferFailed(
                    new IOException("No file system available"));
            return;
        }

        FtpListener downloadServer = controlConnection.getServer();
        Gumdrop gumdrop = (downloadServer != null) ? downloadServer.getGumdrop() : null;
        StorageExecutor exec =
                (gumdrop != null) ? gumdrop.getStorageExecutor() : null;
        if (exec == null) {
            cleanup();
            callback.transferFailed(new IOException(
                    "Server not started; cannot open file for download"));
            return;
        }

        exec.submit(controlEndpoint, new Callable<AsyncFile>() {
            @Override
            public AsyncFile call() throws IOException {
                Path asyncPath = fs.resolvePathForAsyncRead(
                        transfer.getPath(),
                        transfer.getRestartOffset(),
                        transfer.getMetadata());
                if (asyncPath == null) {
                    throw new IOException(
                            "Asynchronous file open not supported: "
                                    + transfer.getPath());
                }
                return transport.openFile(exec,
                        asyncPath, StandardOpenOption.READ);
            }
        }, new StorageExecutor.Callback<AsyncFile>() {
            @Override
            public void completed(AsyncFile asyncChannel) {
                try {
                    registerDownloadHandler(controlEndpoint, asyncChannel,
                            transfer, callback);
                } catch (IOException e) {
                    events().warn("warn.ftp_download_registration_failed").thrown(e).emit();
                    try {
                        asyncChannel.close();
                    } catch (IOException closeEx) {
                        LOGGER.log(Level.FINE,
                                FtpProtocolHandler.L10N.getString(
                                        "debug.err_closing_async_channel_after_setup"),
                                closeEx);
                    }
                    cleanup();
                    callback.transferFailed(e);
                }
            }

            @Override
            public void failed(Throwable error) {
                IOException e = (error instanceof IOException)
                        ? (IOException) error
                        : new IOException("Failed to open file: "
                                + transfer.getPath(), error);
                events().warn("warn.ftp_download_open_failed").thrown(e).emit();
                cleanup();
                callback.transferFailed(e);
            }
        });
    }

    /**
     * Registers a data connection's socket channel with the control
     * connection's SelectorLoop, TLS-protecting it (RFC 4217 section 7 PROT P)
     * when {@link #dataProtection} is enabled.
     *
     * <p>Unlike the control connection's own AUTH TLS (an in-band upgrade
     * of an already-open connection), PROT P data connections are
     * TLS-protected from their very first byte - there is no separate
     * handshake command on the data channel - so this always requests an
     * immediately-secure endpoint when protection is on, regardless of
     * whether the control connection itself used implicit or explicit
     * TLS. The SSL engine is built from the same {@link
     * TcpTransportFactory} (and therefore the same keystore/context) that
     * secured the control connection, via {@link
     * FtpListener#getTransportFactory()}.
     */
    private Endpoint registerDataEndpoint(SocketChannel dataSc,
            ProtocolHandler dataHandler, SelectorLoop loop) throws IOException {
        dataSc.configureBlocking(false);

        TcpTransportFactory secureFactory = null;
        if (dataProtection) {
            FtpListener server = controlConnection.getServer();
            TransportFactory factory =
                    server != null ? server.getTransportFactory() : null;
            if (!(factory instanceof TcpTransportFactory)) {
                throw new IOException(
                        "PROT P is active but no TLS-capable transport "
                                + "factory is available for the data connection");
            }
            secureFactory = (TcpTransportFactory) factory;
        }
        Endpoint dataEndpoint =
                transport.createDataEndpoint(dataSc, dataHandler, secureFactory);

        if (dataHandler instanceof UploadTransferHandler) {
            ((UploadTransferHandler) dataHandler).setEndpoint(dataEndpoint);
        }

        transport.registerDataEndpoint(loop, dataSc, dataEndpoint);
        // a transfer whose peer has gone quiet does not hold the connection
        FtpListener limits = controlConnection.getServer();
        if (limits != null) {
            dataEndpoint.setIdleTimeout(limits.getIdleTimeoutMs(), null);
        }
        return dataEndpoint;
    }

    private void registerDownloadHandler(Endpoint controlEndpoint,
            AsyncFile asyncChannel,
            PendingTransfer transfer, TransferCallback callback)
            throws IOException {
        SelectorLoop loop = controlEndpoint.getSelectorLoop();
        SocketChannel dataSc = activeDataConnection.getChannel();

        DownloadTransferHandler downloadHandler =
                new DownloadTransferHandler(asyncChannel, transfer, callback);
        Endpoint dataEndpoint = registerDataEndpoint(dataSc, downloadHandler, loop);
        downloadHandler.setEndpoint(dataEndpoint);
        if (!dataEndpoint.isSecure()) {
            downloadHandler.writeNextChunk();
        }
        // else: deferred to DownloadTransferHandler.securityEstablished()
    }

    /**
     * Starts an asynchronous directory listing (LIST/NLST) using the
     * endpoint write-pacing API.  Listing data is sent in chunks via
     * onWriteReady to avoid blocking.
     *
     * @param controlEndpoint the control connection endpoint
     * @param transfer the pending transfer details
     * @param callback completion callback
     * @throws IOException if setup fails
     */
    public synchronized void startAsyncListing(
            Endpoint controlEndpoint,
            PendingTransfer transfer,
            TransferCallback outcome) throws IOException {
        final TransferCallback callback = untilFinished(outcome);

        if (mode == DataConnectionMode.NONE) {
            throw new IOException("No data connection mode configured");
        }

        this.pendingTransfer = transfer;
        this.transferStartTime = System.currentTimeMillis();
        this.totalBytesTransferred = 0;

        acquireDataConnection(controlEndpoint, callback,
                new DataConnectionReady() {
                    @Override
                    public void ready(FtpDataConnection connection)
                            throws IOException {
                        beginListing(controlEndpoint, transfer, callback);
                    }
                });
    }

    private void beginListing(final Endpoint controlEndpoint,
            final PendingTransfer transfer, final TransferCallback callback) {
        final FtpFileSystem fs = transfer.getHandler().getFileSystem(
                transfer.getMetadata());
        if (fs == null) {
            cleanup();
            callback.transferFailed(
                    new IOException("No file system available"));
            return;
        }

        FtpListener listingServer = controlConnection.getServer();
        Gumdrop gumdrop = (listingServer != null) ? listingServer.getGumdrop() : null;
        StorageExecutor exec =
                (gumdrop != null) ? gumdrop.getStorageExecutor() : null;
        if (exec == null) {
            cleanup();
            callback.transferFailed(new IOException(
                    "Server not started; cannot list directory"));
            return;
        }

        exec.submit(controlEndpoint, new Callable<List<FtpFileInfo>>() {
            @Override
            public List<FtpFileInfo> call() throws IOException {
                List<FtpFileInfo> files = fs.listDirectory(
                        transfer.getPath(), transfer.getMetadata());
                if (files == null) {
                    throw new IOException("Failed to list directory: "
                            + transfer.getPath());
                }
                return files;
            }
        }, new StorageExecutor.Callback<List<FtpFileInfo>>() {
            @Override
            public void completed(List<FtpFileInfo> files) {
                try {
                    registerListingHandler(controlEndpoint, files,
                            transfer, callback);
                } catch (IOException e) {
                    events().warn("warn.ftp_listing_registration_failed").thrown(e).emit();
                    cleanup();
                    callback.transferFailed(e);
                }
            }

            @Override
            public void failed(Throwable error) {
                IOException e = (error instanceof IOException)
                        ? (IOException) error
                        : new IOException("Failed to list directory: "
                                + transfer.getPath(), error);
                events().warn("warn.ftp_listing_failed").thrown(e).emit();
                cleanup();
                callback.transferFailed(e);
            }
        });
    }

    private void registerListingHandler(Endpoint controlEndpoint,
            List<FtpFileInfo> files, PendingTransfer transfer,
            TransferCallback callback) throws IOException {
        SelectorLoop loop = controlEndpoint.getSelectorLoop();
        SocketChannel dataSc = activeDataConnection.getChannel();

        ListingTransferHandler listingHandler =
                new ListingTransferHandler(files, transfer, callback);
        Endpoint dataEndpoint = registerDataEndpoint(dataSc, listingHandler, loop);
        listingHandler.setEndpoint(dataEndpoint);
        if (!dataEndpoint.isSecure()) {
            listingHandler.sendNextChunk();
        }
        // else: deferred to ListingTransferHandler.securityEstablished()
    }

    /**
     * Starts an asynchronous upload (STOR) using the endpoint
     * read-pause API.  Data arrives via the data endpoint's
     * {@code receive()} method and is written to the file channel.
     *
     * @param controlEndpoint the control connection endpoint
     * @param transfer the pending transfer details
     * @param callback completion callback
     * @throws IOException if setup fails
     */
    public synchronized void startAsyncUpload(
            Endpoint controlEndpoint,
            PendingTransfer transfer,
            TransferCallback outcome) throws IOException {
        final TransferCallback callback = untilFinished(outcome);

        if (mode == DataConnectionMode.NONE) {
            throw new IOException("No data connection mode configured");
        }

        this.pendingTransfer = transfer;
        this.transferStartTime = System.currentTimeMillis();
        this.totalBytesTransferred = 0;

        acquireDataConnection(controlEndpoint, callback,
                new DataConnectionReady() {
                    @Override
                    public void ready(FtpDataConnection connection)
                            throws IOException {
                        beginUpload(controlEndpoint, transfer, callback);
                    }
                });
    }

    /**
     * Result of an offloaded upload open: channel plus append start position.
     */
    private static final class UploadOpenResult {
        final AsyncFile channel;
        final long initialPosition;
        final String targetPath;
        // size of the file the upload replaced, given back to the quota
        final long replacedBytes;

        UploadOpenResult(AsyncFile channel,
                long initialPosition, String targetPath, long replacedBytes) {
            this.channel = channel;
            this.initialPosition = initialPosition;
            this.targetPath = targetPath;
            this.replacedBytes = replacedBytes;
        }
    }

    private void beginUpload(final Endpoint controlEndpoint,
            final PendingTransfer transfer, final TransferCallback callback) {
        final FtpFileSystem fs = transfer.getHandler().getFileSystem(
                transfer.getMetadata());
        if (fs == null) {
            cleanup();
            callback.transferFailed(
                    new IOException("No file system available"));
            return;
        }

        try {
            ensureUploadDataEndpointRegistered(controlEndpoint, callback);
        } catch (IOException e) {
            cleanup();
            callback.transferFailed(e);
            return;
        }

        FtpListener uploadServer = controlConnection.getServer();
        Gumdrop gumdrop = (uploadServer != null) ? uploadServer.getGumdrop() : null;
        StorageExecutor exec =
                (gumdrop != null) ? gumdrop.getStorageExecutor() : null;
        if (exec == null) {
            cleanup();
            callback.transferFailed(new IOException(
                    "Server not started; cannot open file for upload"));
            return;
        }

        exec.submit(controlEndpoint, new Callable<UploadOpenResult>() {
            @Override
            public UploadOpenResult call() throws IOException {
                String targetPath = transfer.getPath();
                if (transfer.getType() == TransferType.UPLOAD
                        && targetPath.isEmpty()) {
                    FtpFileSystem.UniqueNameResult uniqueResult =
                            fs.generateUniqueName(
                                    "/", null, transfer.getMetadata());
                    if (uniqueResult.getResult()
                            != FtpFileOperationResult.SUCCESS) {
                        throw new IOException(
                                "Failed to generate unique filename");
                    }
                    targetPath = uniqueResult.getUniquePath();
                }

                Path asyncPath = fs.resolvePathForAsyncWrite(
                        targetPath, transfer.isAppend(),
                        transfer.getMetadata());
                if (asyncPath == null) {
                    throw new IOException(
                            "Asynchronous file open not supported: "
                                    + targetPath);
                }
                // An asynchronous file rejects StandardOpenOption.APPEND
                // (UnsupportedOperationException), so an append is a plain
                // write positioned at the current end of the file below.
                StandardOpenOption[] options = transfer.isAppend()
                        ? new StandardOpenOption[]{
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE}
                        : new StandardOpenOption[]{
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING};
                long replaced = 0;
                if (!transfer.isAppend()) {
                    FtpFileInfo existing = fs.getFileInfo(
                            targetPath, transfer.getMetadata());
                    if (existing != null && existing.isFile()) {
                        replaced = Math.max(0L, existing.getSize());
                    }
                }
                AsyncFile asyncChannel =
                        transport.openFile(exec, asyncPath, options);
                long initialPosition = 0;
                if (transfer.isAppend()) {
                    initialPosition = asyncChannel.size();
                }
                return new UploadOpenResult(
                        asyncChannel, initialPosition, targetPath, replaced);
            }
        }, new StorageExecutor.Callback<UploadOpenResult>() {
            @Override
            public void completed(UploadOpenResult openResult) {
                try {
                    registerUploadHandler(controlEndpoint, openResult,
                            transfer, callback);
                } catch (IOException e) {
                    events().warn("warn.ftp_upload_registration_failed").thrown(e).emit();
                    try {
                        openResult.channel.close();
                    } catch (IOException closeEx) {
                        LOGGER.log(Level.FINE,
                                FtpProtocolHandler.L10N.getString(
                                        "debug.err_closing_async_channel_after_setup"),
                                closeEx);
                    }
                    cleanup();
                    callback.transferFailed(e);
                }
            }

            @Override
            public void failed(Throwable error) {
                IOException e = (error instanceof IOException)
                        ? (IOException) error
                        : new IOException("Failed to open file for upload",
                                error);
                events().warn("warn.ftp_upload_open_failed").thrown(e).emit();
                cleanup();
                callback.transferFailed(e);
            }
        });
    }

    private void registerUploadHandler(Endpoint controlEndpoint,
            UploadOpenResult openResult, PendingTransfer transfer,
            TransferCallback callback) throws IOException {
        if (uploadStagingHandler == null || pendingUploadDataEndpoint == null) {
            throw new IOException("Upload data endpoint not registered");
        }
        String quotaUser = transfer.getMetadata().getAuthenticatedUser();
        if (quotaUser != null && openResult.replacedBytes > 0) {
            // truncated by the open: what it held is no longer stored
            transfer.getHandler().recordBytesRemoved(
                    quotaUser, openResult.replacedBytes, transfer.getMetadata());
        }
        UploadTransferHandler uploadHandler =
                new UploadTransferHandler(
                        openResult.channel, transfer, callback,
                        openResult.initialPosition);
        uploadHandler.setEndpoint(pendingUploadDataEndpoint);
        uploadStagingHandler.handOff(uploadHandler);
    }

    /**
     * Registers the upload data data endpoint immediately so PROT P
     * handshakes and early application data are not dropped while the target
     * file is opened asynchronously on a storage thread.
     */
    private void ensureUploadDataEndpointRegistered(Endpoint controlEndpoint,
            TransferCallback callback) throws IOException {
        if (uploadStagingHandler != null) {
            return;
        }
        if (activeDataConnection == null) {
            throw new IOException("No data connection for upload");
        }
        SocketChannel dataSc = activeDataConnection.getChannel();
        SelectorLoop loop = controlEndpoint.getSelectorLoop();
        uploadStagingHandler = new UploadStagingHandler(callback);
        pendingUploadDataEndpoint = registerDataEndpoint(
                dataSc, uploadStagingHandler, loop);
        uploadStagingHandler.setEndpoint(pendingUploadDataEndpoint);
    }

    /**
     * Buffers inbound data (and TLS readiness) until the upload file channel
     * has been opened and an {@link UploadTransferHandler} is attached.
     */
    private class UploadStagingHandler implements ProtocolHandler {

        private final TransferCallback callback;
        private Endpoint endpoint;
        private UploadTransferHandler delegate;
        private SecurityInfo pendingSecurity;
        private boolean disconnectPending;
        private final Queue<ByteBuffer> pendingData = new ArrayDeque<>();

        UploadStagingHandler(TransferCallback callback) {
            this.callback = callback;
        }

        void setEndpoint(Endpoint endpoint) {
            this.endpoint = endpoint;
        }

        synchronized void handOff(UploadTransferHandler uploadHandler) {
            delegate = uploadHandler;
            SecurityInfo established = pendingSecurity;
            if (established == null && endpoint != null && endpoint.isSecure()) {
                established = endpoint.getSecurityInfo();
            }
            if (established != null && established != NullSecurityInfo.INSTANCE) {
                uploadHandler.securityEstablished(established);
                pendingSecurity = null;
            }
            while (!pendingData.isEmpty()) {
                ByteBuffer queued = pendingData.poll();
                if (queued != null) {
                    uploadHandler.receive(queued);
                    ByteBufferPool.release(queued);
                }
            }
            if (disconnectPending) {
                uploadHandler.disconnected();
            }
        }

        @Override
        public void connected(Endpoint ep) {
        }

        @Override
        public synchronized void receive(ByteBuffer data) {
            if (delegate != null) {
                delegate.receive(data);
                return;
            }
            if (data.remaining() == 0) {
                return;
            }
            ByteBuffer copy = ByteBufferPool.acquire(data.remaining());
            copy.put(data);
            copy.flip();
            pendingData.add(copy);
        }

        @Override
        public synchronized void securityEstablished(SecurityInfo info) {
            if (delegate != null) {
                delegate.securityEstablished(info);
            } else {
                pendingSecurity = info;
            }
        }

        @Override
        public void disconnected() {
            final Endpoint loopEp = endpoint;
            if (loopEp == null) {
                synchronized (this) {
                    disconnectPending = true;
                }
                return;
            }
            // Defer so any application data in the same TLS read batch is
            // delivered via receive() before we mark the upload disconnected.
            loopEp.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (UploadStagingHandler.this) {
                        if (delegate != null) {
                            delegate.disconnected();
                        } else {
                            disconnectPending = true;
                        }
                    }
                }
            });
        }

        @Override
        public void error(Exception e) {
            UploadTransferHandler target;
            synchronized (this) {
                target = delegate;
            }
            if (target != null) {
                target.error(e);
            } else {
                callback.transferFailed(e instanceof IOException
                        ? (IOException) e
                        : new IOException("Upload data connection error", e));
            }
        }
    }

    /**
     * Event-driven listing handler.  Sends listing data in chunks via
     * onWriteReady to avoid blocking the selector loop.
     */
    private class ListingTransferHandler
            implements ProtocolHandler, Runnable {

        private final Iterator<FtpFileInfo> files;
        private final TransferType transferType;
        private final PendingTransfer transfer;
        private final TransferCallback callback;
        private Endpoint dataEndpoint;

        // A formatted line that didn't fully fit in the last pooled buffer
        // and must be finished before formatting any further entries. Lines
        // are formatted one at a time as the buffer is filled, rather than
        // building the whole directory listing into one StringBuilder ->
        // String -> byte[] up front and holding that single buffer for the
        // entire life of the transfer - mirrors the pooled, write-paced
        // pattern DownloadTransferHandler already uses for file transfers.
        private byte[] carry;
        private int carryOffset;

        ListingTransferHandler(List<FtpFileInfo> files,
                PendingTransfer transfer,
                TransferCallback callback) {
            this.files = files.iterator();
            this.transferType = transfer.getType();
            this.transfer = transfer;
            this.callback = callback;
        }

        void setEndpoint(Endpoint endpoint) {
            this.dataEndpoint = endpoint;
        }

        @Override
        public void run() {
            sendNextChunk();
        }

        void sendNextChunk() {
            ByteBuffer buf = ByteBufferPool.acquire(TRANSFER_BUFFER_SIZE);
            fillBuffer(buf);
            buf.flip();
            if (buf.hasRemaining()) {
                totalBytesTransferred += buf.remaining();
                dataEndpoint.send(buf);
            }
            ByteBufferPool.release(buf);

            if (carry != null || files.hasNext()) {
                dataEndpoint.onWriteReady(this);
            } else {
                finishListing();
            }
        }

        /**
         * Fills {@code buf} with as many formatted entries as fit, carrying
         * over any partially-written line to the next call.
         */
        private void fillBuffer(ByteBuffer buf) {
            if (carry != null) {
                int n = Math.min(buf.remaining(), carry.length - carryOffset);
                buf.put(carry, carryOffset, n);
                carryOffset += n;
                if (carryOffset >= carry.length) {
                    carry = null;
                    carryOffset = 0;
                } else {
                    return;
                }
            }
            while (files.hasNext() && buf.hasRemaining()) {
                byte[] lineBytes = formatLine(files.next())
                        .getBytes(StandardCharsets.UTF_8);
                if (lineBytes.length <= buf.remaining()) {
                    buf.put(lineBytes);
                } else {
                    int n = buf.remaining();
                    buf.put(lineBytes, 0, n);
                    carry = lineBytes;
                    carryOffset = n;
                    return;
                }
            }
        }

        private String formatLine(FtpFileInfo file) {
            String body;
            if (transferType == TransferType.NAME_LIST) {
                body = file.getName();
            } else if (transferType == TransferType.MACHINE_LISTING) {
                body = file.formatAsMLSEntry(mlstFacts);
            } else {
                body = file.formatAsListingLine();
            }
            return body + "\r\n";
        }

        private void finishListing() {
            dataEndpoint.onWriteReady(null);
            dataEndpoint.close();
            notifyTransferHandler(true);
            callback.transferComplete(totalBytesTransferred);
        }

        @Override
        public void connected(Endpoint endpoint) {
        }

        @Override
        public void receive(ByteBuffer data) {
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
            // RFC 4217 section 7 PROT P: connected() fires as soon as the raw TCP
            // accept completes, before this endpoint's (server-role) TLS
            // handshake does. Writing then closing before the handshake
            // finishes would abort it mid-flight - see registerListingHandler,
            // which only calls sendNextChunk() directly for plaintext
            // connections and defers to this callback otherwise.
            sendNextChunk();
        }

        @Override
        public void disconnected() {
        }

        @Override
        public void error(Exception e) {
            events().warn("warn.data_connection_error_listing").thrown(e).emit();
            dataEndpoint.close();
            callback.transferFailed(
                    e instanceof IOException
                            ? (IOException) e
                            : new IOException("Listing failed", e));
        }
    }

    /**
     * Event-driven download handler.  Reads chunks from a file via
     * AsyncFile and sends them via the data endpoint,
     * using onWriteReady to pace output.
     */
    private class DownloadTransferHandler
            implements ProtocolHandler, Runnable {

        private final AsyncFile asyncChannel;
        private final PendingTransfer transfer;
        private final TransferCallback callback;
        private final FtpAsciiLineEndings asciiCodec;
        private long filePosition;
        private Endpoint dataEndpoint;

        DownloadTransferHandler(AsyncFile asyncChannel,
                PendingTransfer transfer,
                TransferCallback callback) {
            this.asyncChannel = asyncChannel;
            this.transfer = transfer;
            this.callback = callback;
            this.asciiCodec = isAsciiType(transfer)
                    ? new FtpAsciiLineEndings() : null;
            this.filePosition = transfer.getRestartOffset();
        }

        void setEndpoint(Endpoint endpoint) {
            this.dataEndpoint = endpoint;
        }

        @Override
        public void run() {
            writeNextChunk();
        }

        void writeNextChunk() {
            writeNextChunkAsync();
        }

        private void writeNextChunkAsync() {
            ByteBuffer buf = ByteBufferPool.acquire(TRANSFER_BUFFER_SIZE);
            asyncChannel.read(buf, filePosition, null,
                    new CompletionHandler<Integer, Void>() {
                        @Override
                        public void completed(Integer result, Void attachment) {
                            if (result == null || result <= 0) {
                                ByteBufferPool.release(buf);
                                dataEndpoint.execute(new Runnable() {
                                    @Override
                                    public void run() {
                                        closeAndFinish();
                                    }
                                });
                                return;
                            }
                            final int bytesRead = result;
                            filePosition += bytesRead;
                            totalBytesTransferred += bytesRead;
                            buf.flip();
                            dataEndpoint.execute(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        if (asciiCodec != null) {
                                            ByteBuffer encoded =
                                                    asciiCodec.encode(buf);
                                            dataEndpoint.send(encoded);
                                            ByteBufferPool.release(encoded);
                                        } else {
                                            dataEndpoint.send(buf);
                                        }
                                        ByteBufferPool.release(buf);
                                        dataEndpoint.onWriteReady(
                                                DownloadTransferHandler.this);
                                    } catch (Exception e) {
                                        ByteBufferPool.release(buf);
                                        handleAsyncError(e);
                                    }
                                }
                            });
                        }

                        @Override
                        public void failed(Throwable exc, Void attachment) {
                            ByteBufferPool.release(buf);
                            events().warn("warn.async_file_read_failed").thrown(exc).emit();
                            dataEndpoint.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handleAsyncError(exc);
                                }
                            });
                        }
                    });
        }

        private void closeAndFinish() {
            closeChannels();
            dataEndpoint.onWriteReady(null);
            dataEndpoint.close();
            notifyTransferHandler(true);
            callback.transferComplete(totalBytesTransferred);
        }

        private void closeChannels() {
            if (asyncChannel != null) {
                try {
                    asyncChannel.close();
                } catch (IOException e) {
                    events().warn("warn.err_closing_async_file_channel").thrown(e).emit();
                }
            }
        }

        private void handleAsyncError(Throwable exc) {
            closeChannels();
            dataEndpoint.close();
            IOException ioe = exc instanceof IOException
                    ? (IOException) exc
                    : new IOException("Data transfer error", exc);
            callback.transferFailed(ioe);
        }

        @Override
        public void connected(Endpoint endpoint) {
            // Already connected when registered
        }

        @Override
        public void receive(ByteBuffer data) {
            // Download: we don't expect inbound data
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
            // RFC 4217 section 7 PROT P: connected() fires as soon as the raw TCP
            // accept completes, before this endpoint's (server-role) TLS
            // handshake does. Writing then closing before the handshake
            // finishes would abort it mid-flight - see registerDownloadHandler,
            // which only calls writeNextChunk() directly for plaintext
            // connections and defers to this callback otherwise.
            writeNextChunk();
        }

        @Override
        public void disconnected() {
            closeChannels();
        }

        @Override
        public void error(Exception e) {
            events().warn("warn.data_connection_error").thrown(e).emit();
            closeChannels();
            if (e instanceof IOException) {
                callback.transferFailed((IOException) e);
            } else {
                callback.transferFailed(
                        new IOException("Data transfer error", e));
            }
        }
    }

    /**
     * Event-driven upload handler.  Receives data from the data
     * endpoint and writes it via AsyncFile.
     * Pauses reads while a write is in-flight.
     */
    private class UploadTransferHandler implements ProtocolHandler {

        private final AsyncFile asyncChannel;
        private final PendingTransfer transfer;
        private final TransferCallback callback;
        private long filePosition;
        private boolean writeInFlight;
        private boolean finished;
        private boolean disconnectPending;
        private final boolean asciiMode;
        private final Queue<ByteBuffer> pendingWrites = new ArrayDeque<>();
        private Endpoint dataEndpoint;
        // octets accepted from the client and not yet written, and so not
        // yet charged to the user's quota
        private final java.util.concurrent.atomic.AtomicLong unwritten =
                new java.util.concurrent.atomic.AtomicLong();
        private final String quotaUser;

        UploadTransferHandler(AsyncFile asyncChannel,
                PendingTransfer transfer,
                TransferCallback callback,
                long initialPosition) {
            this.asyncChannel = asyncChannel;
            this.transfer = transfer;
            this.callback = callback;
            this.asciiMode = isAsciiType(transfer);
            this.filePosition = initialPosition;
            this.quotaUser = transfer.getMetadata().getAuthenticatedUser();
        }

        void setEndpoint(Endpoint endpoint) {
            this.dataEndpoint = endpoint;
        }

        @Override
        public void connected(Endpoint endpoint) {
            // Already connected when registered
        }

        @Override
        public void receive(ByteBuffer data) {
            synchronized (this) {
                receiveAsyncLocked(data);
            }
        }

        private void receiveAsync(ByteBuffer data) {
            synchronized (this) {
                receiveAsyncLocked(data);
            }
        }

        private void receiveAsyncLocked(ByteBuffer data) {
            if (finished || data.remaining() == 0) {
                return;
            }
            ByteBuffer buf;
            if (asciiMode) {
                buf = FtpAsciiLineEndings.decode(data);
                if (!buf.hasRemaining()) {
                    // Chunk was only CR bytes; nothing to write.
                    ByteBufferPool.release(buf);
                    return;
                }
            } else {
                buf = ByteBufferPool.acquire(data.remaining());
                buf.put(data);
                buf.flip();
            }
            int size = buf.remaining();
            if (quotaUser != null && !transfer.getHandler().canStore(
                    quotaUser, unwritten.get() + size, transfer.getMetadata())) {
                // the upload would take the user past their quota: stop it
                // here, keeping what was written and charged so far
                ByteBufferPool.release(buf);
                finished = true;
                ByteBuffer queued;
                while ((queued = pendingWrites.poll()) != null) {
                    ByteBufferPool.release(queued);
                }
                dataEndpoint.execute(new Runnable() {
                    @Override
                    public void run() {
                        closeChannels();
                        dataEndpoint.close();
                        callback.transferFailed(new FtpQuotaExceededException());
                    }
                });
                return;
            }
            unwritten.addAndGet(size);
            pendingWrites.add(buf);
            drainPendingWritesLocked();
        }

        private void drainPendingWrites() {
            synchronized (this) {
                drainPendingWritesLocked();
            }
        }

        private void drainPendingWritesLocked() {
            if (writeInFlight || pendingWrites.isEmpty()) {
                return;
            }
            ByteBuffer buf = pendingWrites.poll();
            if (buf == null) {
                return;
            }
            writeInFlight = true;
            dataEndpoint.pauseRead();
            final long pos = filePosition;
            final int queuedSize = buf.remaining();
            asyncChannel.write(buf, pos, null,
                    new CompletionHandler<Integer, Void>() {
                        @Override
                        public void completed(Integer result, Void attachment) {
                            ByteBufferPool.release(buf);
                            unwritten.addAndGet(-queuedSize);
                            if (result != null && result > 0) {
                                filePosition += result;
                                totalBytesTransferred += result;
                                if (quotaUser != null) {
                                    transfer.getHandler().recordBytesAdded(
                                            quotaUser, result, transfer.getMetadata());
                                }
                            }
                            writeInFlight = false;
                            dataEndpoint.execute(new Runnable() {
                                @Override
                                public void run() {
                                    dataEndpoint.resumeRead();
                                    if (!pendingWrites.isEmpty()) {
                                        drainPendingWrites();
                                    } else if (disconnectPending) {
                                        tryCompleteAfterDisconnect();
                                    }
                                }
                            });
                        }

                        @Override
                        public void failed(Throwable exc, Void attachment) {
                            ByteBufferPool.release(buf);
                            unwritten.addAndGet(-queuedSize);
                            writeInFlight = false;
                            events().warn("warn.async_file_write_failed").thrown(exc).emit();
                            dataEndpoint.execute(new Runnable() {
                                @Override
                                public void run() {
                                    if (finished) {
                                        return;
                                    }
                                    finished = true;
                                    closeChannels();
                                    dataEndpoint.close();
                                    callback.transferFailed(
                                            exc instanceof IOException
                                                    ? (IOException) exc
                                                    : new IOException(
                                                            "Upload failed",
                                                            exc));
                                }
                            });
                        }
                    });
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
            // TLS application data is delivered only after the handshake;
            // no separate gating is required here.
        }

        @Override
        public void disconnected() {
            synchronized (this) {
                if (finished) {
                    return;
                }
                disconnectPending = true;
            }
            // Defer completion to the control loop so any TLS application
            // data already decrypted but not yet delivered is processed
            // before we close the async file channel (PROT P uploads).
            if (dataEndpoint != null) {
                dataEndpoint.execute(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (UploadTransferHandler.this) {
                            if (finished) {
                                return;
                            }
                            drainPendingWritesLocked();
                            if (!writeInFlight && pendingWrites.isEmpty()) {
                                tryCompleteAfterDisconnectLocked();
                            }
                        }
                    }
                });
            }
        }

        private void tryCompleteAfterDisconnect() {
            synchronized (this) {
                tryCompleteAfterDisconnectLocked();
            }
        }

        private void tryCompleteAfterDisconnectLocked() {
            if (finished || !disconnectPending) {
                return;
            }
            if (writeInFlight || !pendingWrites.isEmpty()) {
                return;
            }
            finished = true;
            disconnectPending = false;
            closeChannelsLocked();
            if (dataEndpoint.isInputTruncated()) {
                // the end of the connection is the end of the file only if
                // TLS says the peer meant it
                notifyTransferHandler(false);
                callback.transferFailed(new IOException(
                        L10N.getString("err.upload_truncated")));
                return;
            }
            notifyTransferHandler(true);
            callback.transferComplete(totalBytesTransferred);
        }

        @Override
        public void error(Exception e) {
            events().warn("warn.data_connection_error").thrown(e).emit();
            closeChannels();
            if (e instanceof IOException) {
                callback.transferFailed((IOException) e);
            } else {
                callback.transferFailed(
                        new IOException("Data transfer error", e));
            }
        }

        private void closeChannels() {
            synchronized (this) {
                closeChannelsLocked();
            }
        }

        private void closeChannelsLocked() {
            if (writeInFlight) {
                return;
            }
            if (asyncChannel != null) {
                try {
                    asyncChannel.close();
                } catch (IOException e) {
                    events().warn("warn.err_closing_async_file_channel").thrown(e).emit();
                }
            }
        }
    }

    // The transfer is over, however it ended: tell its handler, and stop
    // counting the control connection as busy for it
    private void notifyTransferHandler(boolean success) {
        PendingTransfer transfer;
        synchronized (this) {
            transfer = pendingTransfer;
            pendingTransfer = null;
        }
        if (transfer != null && transfer.getHandler() != null) {
            boolean isUpload = (transfer.getType() == TransferType.UPLOAD);
            transfer.getHandler().transferCompleted(
                    transfer.getPath(),
                    isUpload,
                    totalBytesTransferred,
                    success,
                    transfer.getMetadata());
        }
    }

    /**
     * Returns whether the transfer uses TYPE A (ASCII), which requires
     * NVT-ASCII line-ending conversion per RFC 959 section 3.1.1.1.
     */
    private static boolean isAsciiType(PendingTransfer transfer) {
        return transfer.getMetadata().getTransferType()
                == FtpConnectionMetadata.FtpTransferType.ASCII;
    }
}
