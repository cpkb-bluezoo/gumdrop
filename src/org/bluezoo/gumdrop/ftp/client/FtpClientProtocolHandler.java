/*
 * FtpClientProtocolHandler.java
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

package org.bluezoo.gumdrop.ftp.client;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.Deque;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.ByteStreamLexer;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * FTP client protocol handler implementing RFC 959 (FTP) control-connection
 * commands.
 *
 * <p>Implements a type-safe FTP client state machine ({@code
 * ClientLoginState}, {@code ClientAuthenticatedState}, etc.) and delegates
 * all transport operations to a transport-agnostic {@link Endpoint}.
 *
 * <p>Reply parsing uses a streaming {@link FtpClientLexer} (issue #85):
 * bytes are tokenised as they arrive rather than buffered into whole
 * lines - see {@link ByteStreamLexer}. FTP replies share SMTP's {@code
 * CODE SEP TEXT CRLF} grammar (RFC 959 section 4.2), including multi-line
 * continuation via a dash after the code.
 *
 * <p>This handler covers the control-connection-only commands: USER, PASS,
 * ACCT, AUTH TLS, CWD, CDUP, PWD, TYPE, STRU, MODE, DELE, RMD, MKD, QUIT.
 * Data-connection commands (PASV/EPSV/PORT/EPRT, RETR/STOR/APPE/LIST/
 * NLST/MLSD) are added once the data-connection coordinator is in place.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see ProtocolHandler
 * @see RemoteGreeting
 * @see <a href="https://www.rfc-editor.org/rfc/rfc959">RFC 959 - FTP</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4217">RFC 4217 - AUTH TLS</a>
 */
public final class FtpClientProtocolHandler
        implements ProtocolHandler, ByteStreamLexer.Handler<FtpClientLexer.Token>,
        ClientLoginState, ClientPasswordState, ClientAccountState,
        ClientAuthenticatedState {

    private static final Logger LOGGER =
            Logger.getLogger(FtpClientProtocolHandler.class.getName());

    private EventLogger events() {
        // a handler that is not connected reports through a configuration of its own
        TelemetryConfig telemetry = endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(FtpClientProtocolHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.ftp.L10N");

    private static final String CRLF = "\r\n";

    private final RemoteGreeting handler;
    private Gumdrop gumdrop;

    private Endpoint endpoint;
    private FtpState state = FtpState.DISCONNECTED;
    private boolean secure;

    // Current callback waiting for a response
    private Object currentCallback;

    // Multi-line response accumulation
    private final List<String> multiLineResponse = new ArrayList<String>();
    // The server's replies and listings are not trusted to be of a
    // reasonable size: a server that never ends one would otherwise grow
    // this client's heap without limit.
    int maxReplyLine = 65536;
    int maxReplyBytes = 1048576;
    int maxListingBytes = 33554432;
    private int multiLineBytes;
    private boolean inMultiLineResponse;
    private int multiLineCode;

    // Data connection coordination (RFC 959 section 3.2). Only one transfer can
    // be active at a time (FTP's command sequencing is strictly serial),
    // so this is tracked with plain fields rather than a per-transfer
    // object - see FtpClientDataConnectionCoordinator's class Javadoc and
    // the *DataHandler inner classes below.
    private FtpClientDataConnectionCoordinator dataCoordinator;

    /** Test seam: plaintext data transport factory handed to the coordinator in connected(). */
    TcpTransportFactory dataTransportFactory;

    /** Test seam: how active-mode listeners are opened, handed to the coordinator in connected(). */
    FtpClientDataConnectionCoordinator.ActiveListenerOpener activeListenerOpener;

    /** Test seam: how data endpoints are created, handed to the coordinator in connected(). */
    FtpClientDataConnectionCoordinator.DataConnector dataConnector;

    /** The current active-mode data listener, or null. Package-private for tests. */
    FtpClientDataConnectionCoordinator.ActiveListener activeListener() {
        return dataCoordinator == null ? null : dataCoordinator.activeListener();
    }
    private Endpoint dataEndpoint;
    private boolean dataConnClosed;
    // the transfer in progress did not get, or send, all of its data
    private boolean dataTruncated;
    private static final int UPLOAD_PIECE_SIZE = 32 * 1024;
    private boolean controlAckReceived;
    private final java.io.ByteArrayOutputStream listingBuffer = new java.io.ByteArrayOutputStream();
    private List<FtpFileEntry> pendingListEntries;

    // RFC 4217 section 9 (PROT). The client credentials are supplied by FtpClient
    // (the same ones used for AUTH TLS on the control connection) so data
    // connections can present the same client certificate too; remembered
    // here since PROT is sent well after connect().
    private ServerCredentials dataClientCredentials;
    private String pendingProtLevel;

    // Streaming lexer (issue #85) and per-line parse state. The structured
    // tokens (a reply code and its separator) are short; the length of the
    // text of a reply is limited in token(), where it is read.
    private final FtpClientLexer lexer = new FtpClientLexer(this, Integer.MAX_VALUE);
    private boolean pendingHasCode;
    private int pendingCode;
    private String pendingCodeError;
    private String pendingCodeText = "";
    private String pendingSeparator = "";
    private final StringBuilder replyTextBuilder = new StringBuilder();
    private boolean pendingContinuation;

    /**
     * Creates an FTP client protocol handler.
     *
     * @param handler the server greeting handler
     */
    public FtpClientProtocolHandler(RemoteGreeting handler) {
        if (handler == null) {
            throw new NullPointerException("handler");
        }
        this.handler = handler;
    }

    /**
     * Sets whether this connection started in secure mode.
     *
     * @param secure true for implicit TLS (e.g., FTPS port 990)
     */
    public void setSecure(boolean secure) {
        this.secure = secure;
    }

    /**
     * Sets the runtime this client connection is made under, so the data
     * connection coordinator can obtain an accept loop for active mode
     * (PORT/EPRT) without a singleton.
     *
     * @param gumdrop the runtime this client connection is made under
     */
    public void setGumdrop(Gumdrop gumdrop) {
        this.gumdrop = gumdrop;
    }

    /**
     * Sets the client credentials to present on TLS-protected data
     * connections (RFC 4217 section 9, PROT P). Typically the same credentials
     * configured for the control connection's AUTH TLS.
     *
     * @param clientCredentials the client's own credentials, or null for none
     */
    public void setClientCredentials(ServerCredentials clientCredentials) {
        this.dataClientCredentials = clientCredentials;
    }

    // -- ProtocolHandler (RFC 959 section 4.1.1 - session initiation) --

    @Override
    public void connected(Endpoint ep) {
        this.endpoint = ep;
        this.dataCoordinator = new FtpClientDataConnectionCoordinator(gumdrop, ep);
        if (dataTransportFactory != null) {
            dataCoordinator.setPlainTransportFactory(dataTransportFactory);
        }
        if (activeListenerOpener != null) {
            dataCoordinator.setActiveListenerOpener(activeListenerOpener);
        }
        if (dataConnector != null) {
            dataCoordinator.setDataConnector(dataConnector);
        }
        state = FtpState.CONNECTING;

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.client_connected"), ep.getRemoteAddress()));
        }
    }

    /** RFC 959 section 4.2 - replies are line-oriented: code SP text CRLF. */
    @Override
    public void receive(ByteBuffer data) {
        if (state == FtpState.ERROR) {
            data.position(data.limit());
            return;
        }
        lexer.feed(data);
    }

    @Override
    public void disconnected() {
        if (dataCoordinator != null) {
            dataCoordinator.closeActiveListener();
        }
        events().info("client.info.connection_disconnected").emit();
        state = FtpState.CLOSED;
        handler.onDisconnected();
    }

    /** RFC 4217 section 4 - TLS handshake complete on the control connection. */
    @Override
    public void securityEstablished(SecurityInfo info) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.tls_established"), info.getCipherSuite()));
        }

        if (currentCallback instanceof AuthTlsReplyHandler) {
            AuthTlsReplyHandler callback =
                    (AuthTlsReplyHandler) currentCallback;
            currentCallback = null;
            state = FtpState.CONNECTED;
            callback.handleTlsEstablished(this);
        }
    }

    @Override
    public void error(Exception cause) {
        handleError(new FtpException("Connection error", cause));
    }

    // -- ByteStreamLexer.Handler implementation (issue #85) --

    // RFC 959 section 4.2: CODE [SEP TEXT] CRLF, identical grammar to SMTP (RFC
    // 5321 section 4.2) - see SmtpClientProtocolHandler.token() for the mirrored
    // implementation this is based on.
    @Override
    public boolean token(FtpClientLexer.Token type, ByteBuffer window) {
        switch (type) {
            case CODE:
                pendingHasCode = true;
                ByteBuffer codeCopy = window.duplicate();
                pendingCodeText = decodeAscii(codeCopy);
                if (window.remaining() != 3) {
                    pendingCodeError = MessageFormat.format(
                            L10N.getString("err.invalid_ftp_response"),
                            decodeAscii(window));
                } else {
                    try {
                        pendingCode = parseCode(window);
                    } catch (NumberFormatException e) {
                        pendingCodeError = MessageFormat.format(
                                L10N.getString("err.invalid_ftp_response"),
                                decodeAscii(window));
                    }
                }
                return false;
            case DASH:
                pendingContinuation = true;
                pendingSeparator = "-";
                return true; // latch text mode for the rest of the line
            case SP:
                pendingContinuation = false;
                pendingSeparator = decodeAscii(window);
                return true; // latch text mode for the rest of the line
            case TEXT:
                if (replyTextBuilder.length() + window.remaining() > maxReplyLine) {
                    protocolFailure("Reply line too long");
                    return false;
                }
                replyTextBuilder.append(decodeAscii(window));
                return false;
            case CRLF:
                lexer.resetForNextLine();
                dispatchLine();
                return false;
            default:
                return false;
        }
    }

    // The server broke the protocol: report it and drop the connection
    private void protocolFailure(String reason) {
        if (state == FtpState.ERROR) {
            return;
        }
        handleError(new FtpException(reason));
        if (endpoint != null) {
            endpoint.close();
        }
    }

    @Override
    public void rawBytes(ByteBuffer slice) {
        // The FTP control connection never carries raw binary content -
        // file content flows over the separate data connection - so the
        // lexer never enters a raw escape and this is structurally
        // unreachable.
        events().warn("warn.unexpected_raw_bytes_client").emit();
    }

    @Override
    public void tokenTooLong() {
        // Only the reply code and its separator are structured tokens, and
        // the lexer is built with no cap on them: the reply text, which
        // can be long, is bounded in token(). Structurally unreachable.
        events().warn("warn.unexpected_token_too_long_client").emit();
    }

    private static String decodeAscii(ByteBuffer window) {
        byte[] bytes = new byte[window.remaining()];
        window.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static int parseCode(ByteBuffer window) {
        int base = window.position();
        int code = 0;
        for (int i = 0; i < 3; i++) {
            byte b = window.get(base + i);
            if (b < '0' || b > '9') {
                throw new NumberFormatException();
            }
            code = code * 10 + (b - '0');
        }
        return code;
    }

    private void resetLineState() {
        pendingHasCode = false;
        pendingCode = 0;
        pendingCodeError = null;
        pendingCodeText = "";
        pendingSeparator = "";
        pendingContinuation = false;
        replyTextBuilder.setLength(0);
    }

    // RFC 959 section 4.2 - a complete reply line has been lexed; the code was
    // already resolved from the CODE token's bytes.
    private void dispatchLine() {
        boolean hasCode = pendingHasCode;
        int code = pendingCode;
        String error = pendingCodeError;
        boolean continuation = pendingContinuation;
        String message = replyTextBuilder.toString();
        String rawLine = pendingCodeText + pendingSeparator + message;
        resetLineState();

        if (!hasCode) {
            // A bare CRLF with no reply code at all - silently ignored.
            return;
        }

        // RFC 959 section 4.2: inside a multi-line reply only the line that repeats
        // the opening code followed by a space ends it; any other line, with
        // or without a leading code, is free-form body text.
        if (inMultiLineResponse && (error != null || code != multiLineCode)) {
            multiLineBytes += rawLine.length();
            if (multiLineBytes > maxReplyBytes) {
                protocolFailure("Reply too long");
                return;
            }
            multiLineResponse.add(rawLine);
            return;
        }

        try {
            if (error != null) {
                throw new FtpException(error);
            }

            if (code == 421) {
                handle421ServiceClosing(message);
                return;
            }

            if (continuation) {
                if (!inMultiLineResponse) {
                    inMultiLineResponse = true;
                    multiLineCode = code;
                    multiLineResponse.clear();
                    multiLineBytes = 0;
                }
                multiLineBytes += message.length();
                if (multiLineBytes > maxReplyBytes) {
                    protocolFailure("Reply too long");
                    return;
                }
                multiLineResponse.add(message);
            } else {
                if (inMultiLineResponse) {
                    multiLineResponse.add(message);
                    inMultiLineResponse = false;
                    dispatchResponse(code, multiLineResponse);
                    multiLineResponse.clear();
                } else {
                    List<String> singleLine = new ArrayList<String>();
                    singleLine.add(message);
                    dispatchResponse(code, singleLine);
                }
            }
        } catch (FtpException e) {
            handleError(e);
        } catch (Exception e) {
            handleError(new FtpException("Failed to parse FTP response", e));
        }
    }

    // -- Connection state --

    /**
     * Returns whether the connection is in a usable state.
     *
     * @return true if connected
     */
    public boolean isConnected() {
        return state != FtpState.DISCONNECTED
                && state != FtpState.CLOSED
                && state != FtpState.ERROR;
    }

    /**
     * Returns whether the connection is open.
     *
     * @return true if connected and open
     */
    public boolean isOpen() {
        return isConnected() && endpoint != null && endpoint.isOpen();
    }

    /**
     * Closes the connection.
     */
    public void close() {
        if (state == FtpState.CLOSED) {
            return;
        }
        state = FtpState.CLOSED;
        closeEndpoint();
    }

    private void closeEndpoint() {
        if (endpoint != null) {
            endpoint.close();
        }
    }

    // -- ClientLoginState (RFC 959 section 4.1.1 / RFC 4217 section 4) --

    /** RFC 959 section 4.1.1 - USER command. */
    @Override
    public void user(String username, UserReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("USER " + username, FtpState.USER_SENT);
    }

    /** RFC 4217 section 4 - AUTH TLS command. */
    @Override
    public void authTls(AuthTlsReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("AUTH TLS", FtpState.AUTH_TLS_SENT);
    }

    /** RFC 959 section 4.1.1 - QUIT command. */
    @Override
    public void quit() {
        sendCommand("QUIT", FtpState.QUIT_SENT);
    }

    // -- ClientPasswordState (RFC 959 section 4.1.1 - PASS after USER) --

    /** RFC 959 section 4.1.1 - PASS command. */
    @Override
    public void pass(String password, PassReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("PASS " + password, FtpState.PASS_SENT);
    }

    // -- ClientAccountState (RFC 959 section 4.1.1 - ACCT after 332) --

    /** RFC 959 section 4.1.1 - ACCT command. */
    @Override
    public void acct(String account, AcctReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("ACCT " + account, FtpState.ACCT_SENT);
    }

    // -- ClientAuthenticatedState (RFC 959 section 4.1.2 / section 4.1.3) --

    /** RFC 959 section 4.1.3 - CWD command. */
    @Override
    public void cwd(String pathname, CwdReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("CWD " + pathname, FtpState.CWD_SENT);
    }

    /** RFC 959 section 4.1.3 - CDUP command. */
    @Override
    public void cdup(SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("CDUP", FtpState.CDUP_SENT);
    }

    /** RFC 959 section 4.1.3 - PWD command. */
    @Override
    public void pwd(PwdReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("PWD", FtpState.PWD_SENT);
    }

    /** RFC 959 section 4.1.2 - TYPE command. */
    @Override
    public void type(String type, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("TYPE " + type, FtpState.TYPE_SENT);
    }

    /** RFC 959 section 4.1.2 - STRU command. */
    @Override
    public void stru(String structure, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("STRU " + structure, FtpState.STRU_SENT);
    }

    /** RFC 959 section 4.1.2 - MODE command. */
    @Override
    public void mode(String mode, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("MODE " + mode, FtpState.MODE_SENT);
    }

    /** RFC 959 section 4.1.3 - DELE command. */
    @Override
    public void dele(String pathname, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("DELE " + pathname, FtpState.DELE_SENT);
    }

    /** RFC 959 section 4.1.3 - RMD command. */
    @Override
    public void rmd(String pathname, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("RMD " + pathname, FtpState.RMD_SENT);
    }

    /** RFC 959 section 4.1.3 - MKD command. */
    @Override
    public void mkd(String pathname, MkdReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("MKD " + pathname, FtpState.MKD_SENT);
    }

    /** RFC 959 section 4.1.2 - PASV command. */
    @Override
    public void pasv(PasvReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("PASV", FtpState.PASV_SENT);
    }

    /** RFC 2428 section 3 - EPSV command. */
    @Override
    public void epsv(EpsvReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("EPSV", FtpState.EPSV_SENT);
    }

    /** RFC 959 section 4.1.2 - PORT command. Opens the local active-mode listener first. */
    @Override
    public void port(PortReplyHandler callback) {
        this.currentCallback = callback;
        try {
            InetSocketAddress local = dataCoordinator.openActiveListener();
            byte[] addr = local.getAddress().getAddress();
            if (addr.length != 4) {
                throw new IOException(
                        "PORT requires an IPv4 local address; use EPRT for IPv6");
            }
            int port = local.getPort();
            String cmd = "PORT " + (addr[0] & 0xFF) + "," + (addr[1] & 0xFF) + ","
                    + (addr[2] & 0xFF) + "," + (addr[3] & 0xFF) + ","
                    + ((port >> 8) & 0xFF) + "," + (port & 0xFF);
            sendCommand(cmd, FtpState.PORT_SENT);
        } catch (IOException e) {
            currentCallback = null;
            callback.handleError(this, 0, e.getMessage());
        }
    }

    /** RFC 2428 section 2 - EPRT command. Opens the local active-mode listener first. */
    @Override
    public void eprt(PortReplyHandler callback) {
        this.currentCallback = callback;
        try {
            InetSocketAddress local = dataCoordinator.openActiveListener();
            InetAddress addr = local.getAddress();
            int af = (addr instanceof Inet6Address) ? 2 : 1;
            String cmd = "EPRT |" + af + "|" + addr.getHostAddress() + "|" + local.getPort() + "|";
            sendCommand(cmd, FtpState.EPRT_SENT);
        } catch (IOException e) {
            currentCallback = null;
            callback.handleError(this, 0, e.getMessage());
        }
    }

    /** RFC 4217 section 8 - PBSZ command. */
    @Override
    public void pbsz(int size, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        sendCommand("PBSZ " + size, FtpState.PBSZ_SENT);
    }

    /** RFC 4217 section 9 - PROT command. */
    @Override
    public void prot(String level, SimpleReplyHandler callback) {
        this.currentCallback = callback;
        this.pendingProtLevel = level;
        sendCommand("PROT " + level, FtpState.PROT_SENT);
    }

    /**
     * RFC 959 section 4.1.3 - RETR command. In passive mode ({@code dataAddress}
     * non-null) the data connection is opened first, and RETR is sent
     * once it connects (see {@link DownloadDataHandler}); in active mode
     * ({@code dataAddress == null}, following a successful {@link #port}/
     * {@link #eprt}) RETR is sent immediately, since the listener is
     * already open.
     */
    @Override
    public void retr(String pathname, InetSocketAddress dataAddress,
            RetrReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        DownloadDataHandler handler =
                new DownloadDataHandler(pathname, callback, activeMode);
        if (activeMode) {
            sendCommand("RETR " + pathname, FtpState.RETR_SENT);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    /** RFC 959 section 4.1.3 - STOR command. See {@link #retr}. */
    @Override
    public void stor(String pathname, InetSocketAddress dataAddress,
            StorReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        UploadDataHandler handler =
                new UploadDataHandler(pathname, false, callback, activeMode);
        if (activeMode) {
            sendCommand("STOR " + pathname, FtpState.STOR_SENT);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    /** RFC 959 section 4.1.3 - APPE command. See {@link #retr}. */
    @Override
    public void appe(String pathname, InetSocketAddress dataAddress,
            StorReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        UploadDataHandler handler =
                new UploadDataHandler(pathname, true, callback, activeMode);
        if (activeMode) {
            sendCommand("APPE " + pathname, FtpState.APPE_SENT);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    /** RFC 959 section 4.1.3 - LIST command. See {@link #retr}. */
    @Override
    public void list(String pathname, InetSocketAddress dataAddress,
            ListReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        ListingDataHandler handler =
                new ListingDataHandler("LIST", pathname, callback, activeMode);
        if (activeMode) {
            sendListingCommand(handler);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    /** RFC 959 section 4.1.3 - NLST command. See {@link #retr}. */
    @Override
    public void nlst(String pathname, InetSocketAddress dataAddress,
            ListReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        ListingDataHandler handler =
                new ListingDataHandler("NLST", pathname, callback, activeMode);
        if (activeMode) {
            sendListingCommand(handler);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    /** RFC 3659 section 7 - MLSD command. See {@link #retr}. */
    @Override
    public void mlsd(String pathname, InetSocketAddress dataAddress,
            ListReplyHandler callback) {
        beginDataTransfer(callback);
        boolean activeMode = (dataAddress == null);
        ListingDataHandler handler =
                new ListingDataHandler("MLSD", pathname, callback, activeMode);
        if (activeMode) {
            sendListingCommand(handler);
            dataCoordinator.acceptNext(handler);
        } else {
            dataCoordinator.connect(dataAddress, handler);
        }
    }

    private void sendListingCommand(ListingDataHandler handler) {
        String full = (handler.pathname == null || handler.pathname.isEmpty())
                ? handler.command : handler.command + " " + handler.pathname;
        FtpState newState = "NLST".equals(handler.command) ? FtpState.NLST_SENT
                : "MLSD".equals(handler.command) ? FtpState.MLSD_SENT : FtpState.LIST_SENT;
        sendCommand(full, newState);
    }

    private void beginDataTransfer(Object callback) {
        this.currentCallback = callback;
        this.dataEndpoint = null;
        this.dataConnClosed = false;
        this.dataTruncated = false;
        this.controlAckReceived = false;
        this.listingBuffer.reset();
        this.pendingListEntries = null;
    }

    // -- Command sending --

    private static void rejectCrlf(String text) {
        if (text != null && (text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0
                || text.indexOf('\u0000') >= 0)) {
            throw new IllegalArgumentException("FTP command must not contain CR, LF or NUL");
        }
    }

    private void sendCommand(String command, FtpState newState) {
        if (!isConnected()) {
            handler.onError(new FtpException("Not connected"));
            return;
        }
        rejectCrlf(command);

        this.state = newState;

        String full = command + CRLF;
        ByteBuffer buf = ByteBuffer.wrap(full.getBytes(StandardCharsets.US_ASCII));
        endpoint.send(buf);

        if (LOGGER.isLoggable(Level.FINE)) {
            if (command.startsWith("PASS ")) {
                LOGGER.fine(L10N.getString("debug.sent_ftp_command_pass"));
            } else {
                LOGGER.fine(MessageFormat.format(L10N.getString("debug.sent_ftp_command"), command));
            }
        }
    }

    // -- Response handling --

    /** RFC 959 section 4.2 - 421 service not available, closing control connection. */
    private void handle421ServiceClosing(String message) {
        state = FtpState.CLOSED;

        if (currentCallback instanceof ReplyHandler) {
            ((ReplyHandler) currentCallback).handleServiceClosing(message);
        } else {
            handler.handleServiceUnavailable("421 " + message);
        }

        closeEndpoint();
    }

    private void dispatchResponse(int code, List<String> messages) {
        if (state == FtpState.CLOSED || state == FtpState.DISCONNECTED) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(L10N.getString("debug.ignoring_response_in_state"), state, code));
            }
            return;
        }

        String message = messages.isEmpty() ? "" : messages.get(0);

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.received_ftp_response"), code, message));
        }

        switch (state) {
            case CONNECTING:
                dispatchGreeting(code, message);
                break;
            case USER_SENT:
                dispatchUserReply(code, message);
                break;
            case PASS_SENT:
                dispatchPassReply(code, message);
                break;
            case ACCT_SENT:
                dispatchAcctReply(code, message);
                break;
            case AUTH_TLS_SENT:
                dispatchAuthTlsReply(code, message);
                break;
            case CWD_SENT:
                dispatchCwdReply(code, message);
                break;
            case CDUP_SENT:
                dispatchSimpleReply(code, message);
                break;
            case PWD_SENT:
                dispatchPwdReply(code, message);
                break;
            case TYPE_SENT:
            case STRU_SENT:
            case MODE_SENT:
            case DELE_SENT:
            case RMD_SENT:
                dispatchSimpleReply(code, message);
                break;
            case MKD_SENT:
                dispatchMkdReply(code, message);
                break;
            case PASV_SENT:
                dispatchPasvReply(code, message);
                break;
            case EPSV_SENT:
                dispatchEpsvReply(code, message);
                break;
            case PORT_SENT:
            case EPRT_SENT:
                dispatchPortReply(code, message);
                break;
            case PBSZ_SENT:
                dispatchSimpleReply(code, message);
                break;
            case PROT_SENT:
                dispatchProtReply(code, message);
                break;
            case RETR_SENT:
            case STOR_SENT:
            case APPE_SENT:
            case LIST_SENT:
            case NLST_SENT:
            case MLSD_SENT:
                dispatchTransferControlReply(code, message);
                break;
            case QUIT_SENT:
                state = FtpState.CLOSED;
                closeEndpoint();
                break;
            default:
                events().warn("warn.unexpected_response_in_state")
                        .attr("state", String.valueOf(state))
                        .attr("code", code)
                        .attr("message", message).emit();
        }
    }

    /** RFC 959 section 4.2 - 220 greeting or service unavailable. */
    private void dispatchGreeting(int code, String message) {
        if (code == 220) {
            state = FtpState.CONNECTED;
            handler.onConnected(endpoint);
            handler.handleGreeting(this, message);
        } else {
            state = FtpState.ERROR;
            handler.handleServiceUnavailable(code + " " + message);
            close();
        }
    }

    /** RFC 959 section 4.1.1 - 230 logged in, 331 need password, 332 need account. */
    private void dispatchUserReply(int code, String message) {
        UserReplyHandler callback = (UserReplyHandler) currentCallback;
        currentCallback = null;

        if (code == 230) {
            state = FtpState.AUTHENTICATED;
            callback.handleUserAccepted(this);
        } else if (code == 331) {
            state = FtpState.CONNECTED;
            callback.handlePasswordRequired(this);
        } else if (code == 332) {
            state = FtpState.CONNECTED;
            callback.handleAccountRequired(this);
        } else {
            state = FtpState.CONNECTED;
            callback.handleRejected(this, message);
        }
    }

    /** RFC 959 section 4.1.1 - 230 logged in, 332 need account, else rejected. */
    private void dispatchPassReply(int code, String message) {
        PassReplyHandler callback = (PassReplyHandler) currentCallback;
        currentCallback = null;

        if (code == 230) {
            state = FtpState.AUTHENTICATED;
            callback.handleAuthenticated(this);
        } else if (code == 332) {
            state = FtpState.CONNECTED;
            callback.handleAccountRequired(this);
        } else {
            state = FtpState.CONNECTED;
            callback.handleAuthFailed(this, message);
        }
    }

    /** RFC 959 section 4.1.1 - 230 logged in, else rejected. */
    private void dispatchAcctReply(int code, String message) {
        AcctReplyHandler callback = (AcctReplyHandler) currentCallback;
        currentCallback = null;

        if (code == 230) {
            state = FtpState.AUTHENTICATED;
            callback.handleAuthenticated(this);
        } else {
            state = FtpState.CONNECTED;
            callback.handleAuthFailed(this, message);
        }
    }

    /** RFC 4217 section 4 - 234 ready for TLS, else unavailable. */
    private void dispatchAuthTlsReply(int code, String message) {
        AuthTlsReplyHandler callback = (AuthTlsReplyHandler) currentCallback;

        if (code == 234) {
            try {
                endpoint.startTLS();
            } catch (IOException e) {
                currentCallback = null;
                state = FtpState.CONNECTED;
                callback.handleTlsUnavailable(this);
            }
        } else {
            currentCallback = null;
            state = FtpState.CONNECTED;
            callback.handleTlsUnavailable(this);
        }
    }

    /** RFC 959 section 4.1.3 - 250 directory changed, else error. */
    private void dispatchCwdReply(int code, String message) {
        CwdReplyHandler callback = (CwdReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code == 250) {
            callback.handleOk(this);
        } else {
            callback.handleError(this, code, message);
        }
    }

    /** RFC 959 section 4.1.3 - 257 "pathname" [commentary]. */
    private void dispatchPwdReply(int code, String message) {
        PwdReplyHandler callback = (PwdReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code == 257) {
            callback.handlePathname(parseQuotedPathname(message), this);
        } else {
            callback.handleError(this, code, message);
        }
    }

    /** RFC 959 section 4.1.3 - 257 "pathname" [commentary]. */
    private void dispatchMkdReply(int code, String message) {
        MkdReplyHandler callback = (MkdReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code == 257) {
            callback.handlePathname(parseQuotedPathname(message), this);
        } else {
            callback.handleError(this, code, message);
        }
    }

    /** RFC 959 section 4.1.2 - 227 Entering Passive Mode (h1,h2,h3,h4,p1,p2). */
    private void dispatchPasvReply(int code, String message) {
        PasvReplyHandler callback = (PasvReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code == 227) {
            try {
                callback.handlePassive(controlHostAddress(parsePasvPort(message)), this);
            } catch (RuntimeException e) {
                callback.handleError(this, code, "Malformed PASV reply: " + message);
            }
        } else {
            callback.handleError(this, code, message);
        }
    }

    /** RFC 2428 section 3 - 229 Entering Extended Passive Mode (|||port|). */
    private void dispatchEpsvReply(int code, String message) {
        EpsvReplyHandler callback = (EpsvReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code == 229) {
            try {
                int port = parseEpsvPort(message);
                InetAddress host =
                        ((InetSocketAddress) endpoint.getRemoteAddress()).getAddress();
                callback.handlePassive(new InetSocketAddress(host, port), this);
            } catch (RuntimeException e) {
                callback.handleError(this, code, "Malformed EPSV reply: " + message);
            }
        } else {
            callback.handleError(this, code, message);
        }
    }

    /** RFC 959 section 4.1.2 - PORT/EPRT: 2xx accepted, else rejected. */
    private void dispatchPortReply(int code, String message) {
        PortReplyHandler callback = (PortReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code >= 200 && code < 300) {
            callback.handleOk(this);
        } else {
            dataCoordinator.closeActiveListener();
            callback.handleError(this, code, message);
        }
    }

    /**
     * RFC 4217 section 9 - PROT: 2xx accepted (arms/disarms data-connection TLS
     * protection for subsequent passive-mode transfers), else rejected.
     */
    private void dispatchProtReply(int code, String message) {
        SimpleReplyHandler callback = (SimpleReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;
        String level = pendingProtLevel;
        pendingProtLevel = null;

        if (code >= 200 && code < 300) {
            dataCoordinator.setDataProtection("P".equalsIgnoreCase(level), dataClientCredentials);
            callback.handleOk(this);
        } else {
            callback.handleError(this, code, message);
        }
    }

    /**
     * RFC 959 section 4.2 - the control-connection side of a RETR/STOR/APPE/
     * LIST/NLST/MLSD transfer: 1xx is a preliminary "starting" reply
     * (ignored - the data connection itself is what matters), 2xx is the
     * final success reply, anything else fails the transfer.
     */
    private void dispatchTransferControlReply(int code, String message) {
        if (code == 150 || code == 125) {
            return;
        }
        if (code >= 200 && code < 300) {
            controlAckReceived = true;
            maybeCompleteTransfer();
            return;
        }
        failActiveTransfer(code, message);
    }

    /**
     * Fires the transfer's completion callback once both signals have
     * arrived: the data connection reached EOF, and the control
     * connection's final reply was received. Either can arrive first.
     */
    private void maybeCompleteTransfer() {
        if (!dataConnClosed || !controlAckReceived) {
            return;
        }
        Object callback = currentCallback;
        if (callback == null) {
            return;
        }
        if (dataTruncated) {
            // whatever the server says, the whole has not arrived
            dataTruncated = false;
            failActiveTransfer(0, L10N.getString(callback instanceof StorReplyHandler
                    ? "err.upload_truncated" : "err.download_truncated"));
            return;
        }
        currentCallback = null;
        state = FtpState.AUTHENTICATED;
        dataEndpoint = null;
        dataConnClosed = false;
        controlAckReceived = false;

        if (callback instanceof RetrReplyHandler) {
            ((RetrReplyHandler) callback).handleTransferComplete(this);
        } else if (callback instanceof StorReplyHandler) {
            ((StorReplyHandler) callback).handleTransferComplete(this);
        } else if (callback instanceof ListReplyHandler) {
            List<FtpFileEntry> entries =
                    pendingListEntries != null ? pendingListEntries : new ArrayList<FtpFileEntry>();
            pendingListEntries = null;
            ((ListReplyHandler) callback).handleEntries(entries, this);
        }
    }

    /**
     * Fails the active transfer, from either a bad control reply ({@code
     * code} nonzero) or a data-connection error ({@code code == 0}).
     * Idempotent: a transfer already failed or completed has no callback
     * left to notify.
     */
    private void failActiveTransfer(int code, String message) {
        Object callback = currentCallback;
        if (callback == null) {
            return;
        }
        currentCallback = null;
        state = FtpState.AUTHENTICATED;
        if (dataEndpoint != null) {
            dataEndpoint.close();
        }
        dataCoordinator.closeActiveListener();
        dataEndpoint = null;
        dataConnClosed = false;
        controlAckReceived = false;
        pendingListEntries = null;

        if (callback instanceof RetrReplyHandler) {
            ((RetrReplyHandler) callback).handleTransferFailed(this, code, message);
        } else if (callback instanceof StorReplyHandler) {
            ((StorReplyHandler) callback).handleTransferFailed(this, code, message);
        } else if (callback instanceof ListReplyHandler) {
            ((ListReplyHandler) callback).handleTransferFailed(this, code, message);
        }
    }

    /**
     * The data connection goes to the host the control connection is
     * connected to, as EPSV does, whatever address the server puts in its
     * 227 reply: a server could otherwise send the client to another host
     * (FTP bounce, or a request into the client's own network).
     */
    private InetSocketAddress controlHostAddress(int port) {
        SocketAddress remote = endpoint == null ? null : endpoint.getRemoteAddress();
        if (!(remote instanceof InetSocketAddress)) {
            throw new IllegalArgumentException("no control connection address");
        }
        return new InetSocketAddress(((InetSocketAddress) remote).getAddress(), port);
    }

    /**
     * Parses a 227 reply's port: {@code (h1,h2,h3,h4,p1,p2)} anywhere in
     * the reply text (RFC 959 section 4.1.2 does not fix the surrounding wording,
     * only the parenthesised tuple). The address fields are checked but
     * not used.
     */
    private static int parsePasvPort(String message) {
        int start = message.indexOf('(');
        int end = message.indexOf(')', start + 1);
        if (start < 0 || end < 0) {
            throw new IllegalArgumentException("no address tuple in PASV reply");
        }
        String[] parts = message.substring(start + 1, end).split(",");
        if (parts.length != 6) {
            throw new IllegalArgumentException("expected 6 fields in PASV reply");
        }
        for (int i = 0; i < 4; i++) {
            int octet = Integer.parseInt(parts[i].trim());
            if (octet < 0 || octet > 255) {
                throw new IllegalArgumentException("invalid PASV octet: " + octet);
            }
        }
        int p1 = Integer.parseInt(parts[4].trim());
        int p2 = Integer.parseInt(parts[5].trim());
        if (p1 < 0 || p1 > 255 || p2 < 0 || p2 > 255) {
            throw new IllegalArgumentException("invalid PASV port");
        }
        return (p1 << 8) | p2;
    }

    /**
     * Parses a 229 reply's port: {@code (d net-prt d net-addr d tcp-port
     * d)} per RFC 2428 section 3, where {@code d} is a delimiter byte and
     * net-prt/net-addr are conventionally empty for EPSV's own reply,
     * e.g. {@code (|||6446|)}. Tolerant of any delimiter character and of
     * non-empty net-prt/net-addr fields, taking the last non-empty
     * numeric field as the port.
     */
    private static int parseEpsvPort(String message) {
        int start = message.indexOf('(');
        int end = message.indexOf(')', start + 1);
        if (start < 0 || end < 0 || end == start + 1) {
            throw new IllegalArgumentException("no port tuple in EPSV reply");
        }
        String content = message.substring(start + 1, end);
        char delim = content.charAt(0);
        // Walk delim-separated fields from the end (manual parsing rather
        // than java.util.regex, per project style) taking the last
        // non-empty field as the port.
        int fieldEnd = content.length();
        while (fieldEnd > 0) {
            int sep = content.lastIndexOf(delim, fieldEnd - 1);
            String field = content.substring(sep + 1, fieldEnd);
            if (!field.isEmpty()) {
                return Integer.parseInt(field);
            }
            if (sep < 0) {
                break;
            }
            fieldEnd = sep;
        }
        throw new IllegalArgumentException("no port found in EPSV reply");
    }

    /**
     * Parses a completed LIST/NLST/MLSD transfer's accumulated text into
     * entries, per {@code command}'s format.
     */
    private List<FtpFileEntry> parseListingBuffer(String command) {
        List<FtpFileEntry> entries = new ArrayList<FtpFileEntry>();
        // decoded once the whole listing is in: a name must not be cut
        // part way through a multi-byte character by where a read ended
        String text = new String(listingBuffer.toByteArray(), StandardCharsets.UTF_8);
        int len = text.length();
        int start = 0;
        while (start < len) {
            int end = text.indexOf('\n', start);
            int next = end < 0 ? len : end + 1;
            if (end < 0) {
                end = len;
            }
            if (end > start && text.charAt(end - 1) == '\r') {
                end--;
            }
            String line = text.substring(start, end);
            start = next;
            if (line.isEmpty()) {
                continue;
            }
            FtpFileEntry entry;
            if ("NLST".equals(command)) {
                entry = FtpFileEntry.parseNlstLine(line);
            } else if ("MLSD".equals(command)) {
                entry = FtpFileEntry.parseMlsdLine(line);
            } else {
                entry = FtpFileEntry.parseListLine(line);
            }
            if (entry != null) {
                // an entry with an unsafe name is not passed on
                entries.add(entry);
            }
        }
        return entries;
    }

    // -- Data connection handlers --

    /** Handles the data connection for a RETR (download). */
    private class DownloadDataHandler implements ProtocolHandler {
        private final String pathname;
        private final RetrReplyHandler callback;
        private final boolean activeMode;
        private Endpoint ep;

        DownloadDataHandler(String pathname, RetrReplyHandler callback,
                boolean activeMode) {
            this.pathname = pathname;
            this.callback = callback;
            this.activeMode = activeMode;
        }

        @Override
        public void connected(Endpoint ep) {
            this.ep = ep;
            dataEndpoint = ep;
            if (!activeMode) {
                sendCommand("RETR " + pathname, FtpState.RETR_SENT);
            }
        }

        @Override
        public void receive(ByteBuffer data) {
            callback.handleContent(data);
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void disconnected() {
            if (ep != null && ep.isInputTruncated()) {
                dataTruncated = true;
            }
            dataConnClosed = true;
            maybeCompleteTransfer();
        }

        @Override
        public void error(Exception cause) {
            failActiveTransfer(0, cause.getMessage());
        }
    }

    /** Handles the data connection for a STOR/APPE (upload). */
    private class UploadDataHandler implements ProtocolHandler, ClientDataSink {
        private final String pathname;
        private final boolean append;
        private final StorReplyHandler callback;
        private final boolean activeMode;
        private Endpoint ep;
        private boolean uploadCloseScheduled;
        private final Deque<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
        private boolean awaitingDrain;
        private boolean finishRequested;
        private Runnable readyCallback;
        private final Runnable drained = new Runnable() {
            @Override
            public void run() {
                // may be run both by the transport and by awaitDrain
                if (awaitingDrain && ep.isOpen() && !uploadCloseScheduled) {
                    awaitingDrain = false;
                    advance();
                }
            }
        };

        UploadDataHandler(String pathname, boolean append, StorReplyHandler callback,
                boolean activeMode) {
            this.pathname = pathname;
            this.append = append;
            this.callback = callback;
            this.activeMode = activeMode;
        }

        @Override
        public void connected(Endpoint ep) {
            this.ep = ep;
            dataEndpoint = ep;
            if (!activeMode) {
                String command = (append ? "APPE " : "STOR ") + pathname;
                FtpState newState = append ? FtpState.APPE_SENT : FtpState.STOR_SENT;
                sendCommand(command, newState);
            }
            if (!ep.isSecure()) {
                callback.handleReadyToSend(this);
            }
            // If secure (RFC 4217 PROT P), connected() fires as soon as the
            // raw TCP connection completes - before the TLS handshake does.
            // Signalling ready here would let the caller write()+finish()
            // (i.e. close()) before the handshake finishes, aborting it
            // mid-flight and silently discarding the write. Wait for
            // securityEstablished() instead, which fires once the
            // handshake genuinely completes.
        }

        @Override
        public void receive(ByteBuffer data) {
            // Uploads are one-directional; the server sends no content.
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
            callback.handleReadyToSend(this);
        }

        @Override
        public void disconnected() {
            if (!dataConnClosed) {
                if (!uploadCloseScheduled) {
                    dataTruncated = true; // closed before finish()
                }
                dataConnClosed = true;
                maybeCompleteTransfer();
            }
        }

        @Override
        public void error(Exception cause) {
            failActiveTransfer(0, cause.getMessage());
        }

        // -- ClientDataSink --
        // Each call is carried out on the data connection's thread, which
        // alone touches the queue and the flags.

        @Override
        public void write(ByteBuffer data) {
            if (ep == null) {
                return;
            }
            final ByteBuffer copy = ByteBuffer.allocate(data.remaining());
            copy.put(data);
            copy.flip();
            ep.execute(new Runnable() {
                @Override
                public void run() {
                    if (finishRequested || dataConnClosed) {
                        return;
                    }
                    unsent.add(copy);
                    if (!awaitingDrain) {
                        advance();
                    }
                }
            });
        }

        @Override
        public void onWriteReady(final Runnable ready) {
            if (ep == null) {
                return;
            }
            ep.execute(new Runnable() {
                @Override
                public void run() {
                    if (finishRequested || dataConnClosed) {
                        return;
                    }
                    readyCallback = ready;
                    if (!awaitingDrain) {
                        awaitDrain();
                    }
                }
            });
        }

        @Override
        public void finish() {
            if (ep == null) {
                return;
            }
            ep.execute(new Runnable() {
                @Override
                public void run() {
                    if (finishRequested || dataConnClosed) {
                        return;
                    }
                    finishRequested = true;
                    // otherwise the last piece to be sent closes
                    if (unsent.isEmpty()) {
                        closeUpload();
                    }
                }
            });
        }

        /** Sends the next piece, or does what was waiting for the last. */
        private void advance() {
            ByteBuffer next = unsent.peek();
            if (next != null) {
                ByteBuffer piece = next.slice();
                int length = Math.min(piece.remaining(), UPLOAD_PIECE_SIZE);
                piece.limit(length);
                next.position(next.position() + length);
                if (!next.hasRemaining()) {
                    unsent.remove();
                }
                ep.send(piece);
                // an endpoint closes itself rather than hold more than its limit
                if (!ep.isOpen()) {
                    dataTruncated = true;
                    unsent.clear();
                    return;
                }
                awaitDrain();
            } else if (finishRequested) {
                closeUpload();
            } else if (readyCallback != null) {
                Runnable ready = readyCallback;
                readyCallback = null;
                ready.run();
            }
        }

        private void awaitDrain() {
            awaitingDrain = true;
            ep.onWriteReady(drained);
            // with nothing pending the transport will not call back
            if (ep.pendingWriteBytes() == 0) {
                ep.execute(drained);
            }
        }

        private void closeUpload() {
            if (uploadCloseScheduled) {
                return;
            }
            uploadCloseScheduled = true;
            if (ep.isSecure()) {
                ep.closeWhenOutboundIdle();
            } else {
                ep.close();
                dataConnClosed = true;
                maybeCompleteTransfer();
            }
        }
    }

    /** Handles the data connection for a LIST/NLST/MLSD (directory listing). */
    private class ListingDataHandler implements ProtocolHandler {
        private final String command;
        private final String pathname;
        private final ListReplyHandler callback;
        private final boolean activeMode;
        private Endpoint ep;
        private boolean listingTooLarge;

        ListingDataHandler(String command, String pathname, ListReplyHandler callback,
                boolean activeMode) {
            this.command = command;
            this.pathname = pathname;
            this.callback = callback;
            this.activeMode = activeMode;
        }

        @Override
        public void connected(Endpoint ep) {
            this.ep = ep;
            dataEndpoint = ep;
            if (!activeMode) {
                sendListingCommand(this);
            }
        }

        @Override
        public void receive(ByteBuffer data) {
            if (listingTooLarge) {
                data.position(data.limit());
                return;
            }
            if (listingBuffer.size() + (long) data.remaining() > maxListingBytes) {
                listingTooLarge = true;
                data.position(data.limit());
                failActiveTransfer(0, "Listing too large");
                return;
            }
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            listingBuffer.write(bytes, 0, bytes.length);
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void disconnected() {
            if (ep != null && ep.isInputTruncated()) {
                dataTruncated = true;
            }
            dataConnClosed = true;
            pendingListEntries = parseListingBuffer(command);
            maybeCompleteTransfer();
        }

        @Override
        public void error(Exception cause) {
            failActiveTransfer(0, cause.getMessage());
        }
    }

    /** CDUP/TYPE/STRU/MODE/DELE/RMD - plain 2xx success, else error. */
    private void dispatchSimpleReply(int code, String message) {
        SimpleReplyHandler callback = (SimpleReplyHandler) currentCallback;
        currentCallback = null;
        state = FtpState.AUTHENTICATED;

        if (code >= 200 && code < 300) {
            callback.handleOk(this);
        } else {
            callback.handleError(this, code, message);
        }
    }

    /**
     * Parses a 257 reply's quoted pathname, undoing RFC 959 section 4.1.3's
     * doubled-quote escaping (a literal {@code "} inside the pathname is
     * sent as {@code ""}). Any trailing commentary after the closing quote
     * is discarded.
     *
     * @param message the reply text following the 257 code, e.g.
     *      {@code "/foo/bar" is current directory}
     * @return the unescaped pathname, or the raw message if it is not
     *      quoted (lenient, in case a server omits the quotes)
     */
    private static String parseQuotedPathname(String message) {
        if (message == null || message.isEmpty() || message.charAt(0) != '"') {
            return message;
        }
        StringBuilder sb = new StringBuilder();
        int len = message.length();
        int i = 1;
        while (i < len) {
            char c = message.charAt(i);
            if (c == '"') {
                if (i + 1 < len && message.charAt(i + 1) == '"') {
                    sb.append('"');
                    i += 2;
                    continue;
                }
                break; // closing quote
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    // -- Error handling --

    private void handleError(FtpException error) {
        events().warn("warn.ftp_client_error").attr("reason", error.getMessage()).emit();
        state = FtpState.ERROR;
        handler.onError(error);
    }
}
