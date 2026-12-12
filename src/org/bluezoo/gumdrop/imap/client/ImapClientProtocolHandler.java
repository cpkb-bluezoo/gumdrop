/*
 * ImapClientProtocolHandler.java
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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.ByteStreamLexer;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.auth.SaslClientMechanism;
import org.bluezoo.gumdrop.auth.SaslUtils;
import org.bluezoo.gumdrop.imap.ImapDeflateLayer;
import org.bluezoo.gumdrop.util.JulWarnings;
import org.bluezoo.gumdrop.util.Tokens;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

import java.util.zip.DataFormatException;

/**
 * IMAP4rev2 client protocol handler (RFC 9051).
 *
 * <p>Implements a type-safe IMAP client state machine with staged
 * callback interfaces constraining which operations are valid at
 * each protocol stage. Tagged command tracking ensures exactly one
 * command is in-flight at a time (RFC 9051 section 5.5).
 *
 * <p>Line parsing uses a streaming {@link ImapClientLexer} (issue #85):
 * bytes are tokenised as they arrive rather than buffered into whole
 * lines — see {@link ByteStreamLexer}. Incoming literal data (FETCH body
 * sections) is delivered via {@link ByteStreamLexer#enterRaw(long)} and
 * still tracked by the pre-existing, unchanged {@link LiteralTracker},
 * which is now driven from {@link #rawBytes(ByteBuffer)} instead of a
 * hand-rolled loop in {@code receive()}.
 *
 * <p>Supported features:
 * <ul>
 *   <li>STARTTLS — RFC 9051 section 6.2.1</li>
 *   <li>SASL AUTHENTICATE with initial response — RFC 4959</li>
 *   <li>IDLE — RFC 2177</li>
 *   <li>NAMESPACE — RFC 2342</li>
 *   <li>MOVE — RFC 6851</li>
 *   <li>APPEND with literal streaming</li>
 *   <li>COMPRESS=DEFLATE — RFC 4978</li>
 *   <li>UTF8=ACCEPT — RFC 6855</li>
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see ProtocolHandler
 * @see RemoteGreeting
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9051">RFC 9051 — IMAP4rev2</a>
 */
public final class ImapClientProtocolHandler
        implements ProtocolHandler, ByteStreamLexer.Handler<ImapClientLexer.Token>,
        LiteralTracker.Callback,
        ClientNotAuthenticatedState, ClientPostStarttls,
        ClientAuthExchange, ClientAuthenticatedState,
        ClientSelectedState, ClientIdleState,
        ClientAppendState {

    private static final Logger LOGGER =
            Logger.getLogger(
                    ImapClientProtocolHandler.class.getName());

    private EventLogger events() {
        // before the handler is connected, events go to a configuration of its own
        TelemetryConfig telemetry = endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(ImapClientProtocolHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.imap.L10N");

    private static final String CRLF = "\r\n";

    private final RemoteGreeting handler;
    private final ImapTagGenerator tagGenerator;

    private Endpoint endpoint;
    private ImapState state = ImapState.DISCONNECTED;
    private boolean secure;

    private String currentTag;
    private Object currentCallback;

    // Streaming lexer (issue #85). No cap on structured tokens (this
    // client trusts the remote server, same principle as
    // Pop3ClientLexer/SmtpClientLexer) and no tag/args split is needed at
    // this layer at all — KEYWORD and TEXT are just concatenated back into
    // one reconstructed line for the existing ImapResponse.parse(String).
    private static final long DEFAULT_COMMAND_TIMEOUT_MS = 5 * 60 * 1000L;
    // A response line, and the capabilities a server lists, are bounded so a
    // hostile server cannot make the client buffer for ever. The line limit
    // is large because a SEARCH result for a big mailbox is one long line.
    private static final int MAX_LINE_LENGTH = 16 * 1024 * 1024;
    private static final int MAX_CAPABILITIES = 1000;
    // The lexer's cap is on the first word of a line (a tag or *); the rest
    // of a line is text, bounded by MAX_LINE_LENGTH as it is collected
    private static final int MAX_WORD_LENGTH = 8192;
    private final ImapClientLexer lexer = new ImapClientLexer(this, MAX_WORD_LENGTH);
    private TimerHandle timer;
    private final StringBuilder lineBuilder = new StringBuilder();
    private boolean allowCleartextAuth;
    private long commandTimeoutMs = DEFAULT_COMMAND_TIMEOUT_MS;

    // Whether we were in SELECTED state before issuing a command
    private boolean wasSelected;

    // Unsolicited event listener
    private MailboxEventListener mailboxEventListener;

    // Capabilities from CAPABILITY response or greeting
    private List<String> capabilities;

    // RFC 4978 — DEFLATE on the wire (null until COMPRESS DEFLATE succeeds)
    private ImapDeflateLayer deflateLayer;

    /** Plaintext inflated before other connections get a turn. */
    private static final int INFLATE_PER_TURN = 65536;

    // Compressed input not yet inflated; null when there is none
    private ByteBuffer compressed;
    private int inflatedThisTurn;
    private boolean inflateStopped;
    private TimerHandle inflateTimer;
    // A FETCH handler has asked for no more until it says so
    private boolean fetchPaused;

    /** Feeds decompressed bytes to the lexer as the deflate layer produces them. */
    private final ImapDeflateLayer.Sink inflatedSink = new ImapDeflateLayer.Sink() {
        @Override
        public boolean inflated(ByteBuffer plaintext) {
            int before = plaintext.position();
            lexer.feed(plaintext);
            inflatedThisTurn += plaintext.position() - before;
            inflateStopped = state != ImapState.CLOSED
                    && (fetchPaused || inflatedThisTurn >= INFLATE_PER_TURN);
            return !inflateStopped && state != ImapState.CLOSED;
        }
    };

    // RFC 6855 — UTF8=ACCEPT
    private boolean utf8AcceptEnabled;
    private boolean notifyEnabled;
    private final List<String> pendingEnabled = new ArrayList<String>();

    // SELECT/EXAMINE accumulation
    private MailboxInfo pendingMailboxInfo;

    // LIST/LSUB streaming
    // (entries delivered as they arrive)

    // SEARCH result accumulation
    private List<Long> searchResults;

    // THREAD result (parenthesized thread data after "THREAD ")
    private String pendingThreadData;

    // FETCH state
    private int fetchMessageNumber;
    private FetchData fetchData;
    private String fetchLiteralSection;
    private LiteralTracker literalTracker;
    /** True between the end of a FETCH literal and the line that follows it. */
    private boolean fetchTailPending;

    // IDLE event handler (separate from currentCallback for clarity)
    private IdleEventHandler idleEventHandler;

    // STORE accumulation
    // (responses streamed as they arrive)

    // EXPUNGE accumulation
    // (responses streamed as they arrive)

    // NAMESPACE/STATUS/COPY response data
    private String namespacePersonal;
    private String namespacePersonalDelimiter;

    private String statusMailbox;
    private int statusMessages;
    private int statusRecent;
    private long statusUidNext;
    private long statusUidValidity;
    private int statusUnseen;
    private String statusMailboxId;

    private long copyUidValidity;
    private String copySourceUids;
    private String copyDestUids;

    /**
     * Creates an IMAP client protocol handler.
     *
     * @param handler the server greeting handler
     */
    public ImapClientProtocolHandler(RemoteGreeting handler) {
        if (handler == null) {
            throw new NullPointerException("handler");
        }
        this.handler = handler;
        this.tagGenerator = new ImapTagGenerator();
        this.capabilities = new ArrayList<String>();
        this.searchResults = new ArrayList<Long>();
    }

    /**
     * Allows a password, or a SASL mechanism that sends one, to go over a
     * connection that is not encrypted. By default it is refused, since
     * anyone able to hide STARTTLS from the server's capabilities could read
     * it. A mechanism that does not send the password, such as SCRAM, is
     * allowed either way.
     *
     * @param allow true to allow it
     */
    public void allowCleartextAuth(boolean allow) {
        this.allowCleartextAuth = allow;
    }

    /**
     * Sets how long a command may go without any reply from the server
     * before the connection is given up. Waiting in IDLE, or for the
     * application to send the data of an APPEND, is not timed.
     *
     * @param millis the time in milliseconds; 0 or less for no limit
     */
    public void setCommandTimeoutMs(long millis) {
        this.commandTimeoutMs = millis;
    }

    /**
     * Sets whether this connection started in secure mode.
     *
     * @param secure true for implicit TLS (IMAPS port 993)
     */
    public void setSecure(boolean secure) {
        this.secure = secure;
    }

    /**
     * Sets the listener for unsolicited mailbox events.
     *
     * @param listener the event listener, or null to clear
     */
    public void setMailboxEventListener(MailboxEventListener listener) {
        this.mailboxEventListener = listener;
    }

    // ── ProtocolHandler ──

    @Override
    public void connected(Endpoint ep) {
        this.endpoint = ep;
        state = ImapState.CONNECTING;

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.client_connected"), ep.getRemoteAddress()));
        }
    }

    @Override
    public void receive(ByteBuffer data) {
        if (deflateLayer == null) {
            lexer.feed(data);
            return;
        }
        ByteBuffer input = data;
        if (compressed != null) {
            // reading is paused while input waits, but what had already
            // been read may still arrive
            input = ByteBuffer.allocate(compressed.remaining() + data.remaining());
            input.put(compressed).put(data).flip();
        }
        inflate(input, input != data);
        data.position(data.limit()); // anything left is held, or followed the close
    }

    /**
     * Inflates until the input is used up, a FETCH handler asks for a pause,
     * or this turn's share is done. What is not inflated is kept compressed,
     * so it takes no more memory than was received.
     *
     * @param owned whether the input may be kept, rather than copied
     */
    private void inflate(ByteBuffer input, boolean owned) {
        boolean waiting = compressed != null;
        inflatedThisTurn = 0;
        inflateStopped = false;
        try {
            if (timer != null) {
                armTimer();
            }
            deflateLayer.inflate(input, inflatedSink);
        } catch (DataFormatException e) {
            compressed = null;
            events().warn("warn.compress_inflate_failed").thrown(e).emit();
            handler.onError(new IOException("DEFLATE decompression failed", e));
            close();
            return;
        }
        if (inflateStopped) {
            if (owned) {
                compressed = input;
            } else {
                ByteBuffer rest = ByteBuffer.allocate(input.remaining());
                rest.put(input).flip();
                compressed = rest;
            }
            endpoint.pauseRead();
            if (!fetchPaused) {
                scheduleInflate();
            }
        } else {
            compressed = null;
            if (waiting && !fetchPaused) {
                endpoint.resumeRead();
            }
        }
    }

    /** Takes up the compressed input again after other work has had a turn. */
    private void scheduleInflate() {
        if (inflateTimer != null) {
            return;
        }
        inflateTimer = endpoint.scheduleTimer(1, new Runnable() {
            @Override
            public void run() {
                inflateTimer = null;
                if (compressed != null && deflateLayer != null
                        && state != ImapState.CLOSED && !fetchPaused) {
                    inflate(compressed, true);
                }
            }
        });
    }

    @Override
    public void disconnected() {
        events().info("info.imap_client_disconnected").emit();
        if (deflateLayer != null) {
            deflateLayer.close();
            deflateLayer = null;
        }
        compressed = null;
        if (inflateTimer != null) {
            inflateTimer.cancel();
            inflateTimer = null;
        }
        state = ImapState.CLOSED;
        cancelTimer();
        handler.onDisconnected();
    }

    @Override
    public void securityEstablished(SecurityInfo info) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.tls_established"), info.getCipherSuite()));
        }

        // What the server said it could do before TLS was said in the clear,
        // where it could have been changed; ask again over TLS
        capabilities.clear();
        handler.onSecurityEstablished(info);

        if (currentCallback instanceof StarttlsReplyHandler) {
            StarttlsReplyHandler callback =
                    (StarttlsReplyHandler) currentCallback;
            currentCallback = null;
            state = ImapState.NOT_AUTHENTICATED;
            callback.handleTlsEstablished(this);
        }
    }

    @Override
    public void error(Exception cause) {
        JulWarnings.transportError(LOGGER, L10N.getString("warn.imap_transport_error"), cause);
        state = ImapState.ERROR;
        handler.onError(cause);
    }

    // ── ByteStreamLexer.Handler implementation (issue #85) ──

    // RFC 9051 section 7: KEYWORD [SP TEXT] CRLF. Unlike the server side,
    // no tag/args split is needed here — KEYWORD and TEXT are just
    // concatenated back into one reconstructed line (identical to what
    // the old whole-line CharBuffer-free byte copy produced) and handed
    // to the existing, unchanged handleResponseLine()/ImapResponse.parse().
    @Override
    public boolean token(ImapClientLexer.Token type, ByteBuffer window) {
        switch (type) {
            case KEYWORD:
            case TEXT:
                if (state == ImapState.CLOSED || state == ImapState.ERROR) {
                    return false;
                }
                if (lineBuilder.length() + window.remaining() > MAX_LINE_LENGTH) {
                    tokenTooLong();
                    return false;
                }
                byte[] bytes = new byte[window.remaining()];
                window.get(bytes);
                lineBuilder.append(new String(bytes, StandardCharsets.US_ASCII));
                return false;
            case SP:
                lineBuilder.append(' ');
                return true; // latch text mode for the rest of the line
            case CRLF:
                dispatchLine();
                return false;
            default:
                return false;
        }
    }

    @Override
    public void rawBytes(ByteBuffer slice) {
        literalTracker.process(slice);
    }

    @Override
    public void tokenTooLong() {
        // The server sent a line no real server would; give up on it
        events().warn("warn.imap_unexpected_token_too_long").emit();
        failServer("Line from server too long");
    }

    /** Gives up on the connection because of what the server sent. */
    private void failServer(String reason) {
        lineBuilder.setLength(0);
        cancelTimer();
        state = ImapState.ERROR;
        handler.onError(new IOException(reason));
        close();
    }

    private void armTimer() {
        cancelTimer();
        if (commandTimeoutMs <= 0 || endpoint == null) {
            return;
        }
        final long limit = commandTimeoutMs;
        timer = endpoint.scheduleTimer(limit, new Runnable() {
            @Override
            public void run() {
                timer = null;
                failServer("no reply within " + limit + " ms");
            }
        });
    }

    private void cancelTimer() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
    }

    private void dispatchLine() {
        String line = lineBuilder.toString();
        lineBuilder.setLength(0);
        if (line.isEmpty()) {
            return;
        }
        if (fetchTailPending) {
            fetchTailPending = false;
            handleFetchTail(line);
        } else {
            handleResponseLine(line);
        }
        if (literalTracker != null) {
            lexer.enterLiteral(literalTracker.getRemaining());
        }
    }

    // ── LiteralTracker.Callback ──

    @Override
    public void literalContent(ByteBuffer data) {
        if (currentCallback instanceof FetchReplyHandler) {
            FetchReplyHandler fetchHandler =
                    (FetchReplyHandler) currentCallback;
            fetchHandler.handleFetchLiteralContent(data);
            if (fetchHandler.wantsPause()) {
                // paused first: the handler may resume at once
                fetchPaused = true;
                endpoint.pauseRead();
                fetchHandler.setResumeCallback(
                        new FetchResumeTask());
            }
        }
    }

    @Override
    public void literalComplete() {
        if (currentCallback instanceof FetchReplyHandler) {
            ((FetchReplyHandler) currentCallback)
                    .handleFetchLiteralEnd(fetchMessageNumber);
        }
        state = ImapState.FETCH_SENT;
        literalTracker = null;
        fetchTailPending = true;
    }

    /**
     * Handles the remainder of a FETCH response after a literal
     * (RFC 9051 section 7.5.2): further data items, possibly another
     * literal, and the closing parenthesis. The items are merged into the
     * {@link FetchData} already delivered for this message.
     */
    private void handleFetchTail(String line) {
        if (fetchData != null) {
            parseFetchData(line, fetchData);
        }
        long literalSize = ImapResponse.parseLiteralSize(line);
        if (literalSize > 0
                && currentCallback instanceof FetchReplyHandler) {
            FetchReplyHandler callback =
                    (FetchReplyHandler) currentCallback;
            fetchLiteralSection = parseFetchBodySection(line);
            callback.handleFetchLiteralBegin(
                    fetchMessageNumber, fetchLiteralSection, literalSize);
            state = ImapState.FETCH_LITERAL;
            literalTracker = new LiteralTracker(literalSize, this);
        }
    }

    // ── Connection state ──

    public boolean isOpen() {
        return endpoint != null && endpoint.isOpen()
                && state != ImapState.DISCONNECTED
                && state != ImapState.CLOSED
                && state != ImapState.ERROR;
    }

    public void close() {
        if (state == ImapState.CLOSED) {
            return;
        }
        state = ImapState.CLOSED;
        cancelTimer();
        literalTracker = null;
        if (endpoint != null) {
            endpoint.close();
        }
    }

    // ── ClientNotAuthenticatedState (RFC 9051 section 6.1–6.2) ──

    // RFC 9051 section 6.1.1 — CAPABILITY command
    @Override
    public void capability(CapabilityReplyHandler callback) {
        this.currentCallback = callback;
        capabilities.clear();
        sendTaggedCommand("CAPABILITY", ImapState.CAPABILITY_SENT);
    }

    // RFC 9051 section 6.2.3 — LOGIN command
    @Override
    public void login(String username, String password,
                      LoginReplyHandler callback) {
        if (!mayAuthenticate(null)) {
            return;
        }
        this.currentCallback = callback;
        sendTaggedCommand("LOGIN " + quoteString(username) + " "
                + quoteString(password), ImapState.LOGIN_SENT);
    }

    // RFC 9051 section 6.2.2 — AUTHENTICATE, RFC 4959 initial response
    @Override
    public void authenticate(String mechanism, byte[] initialResponse,
                             AuthReplyHandler callback) {
        if (!mayAuthenticate(mechanism)) {
            return;
        }
        this.currentCallback = callback;
        StringBuilder cmd = new StringBuilder("AUTHENTICATE ");
        cmd.append(mechanism);
        if (initialResponse != null) {
            cmd.append(" ");
            cmd.append(Base64.getEncoder()
                    .encodeToString(initialResponse));
        }
        sendTaggedCommand(cmd.toString(), ImapState.AUTHENTICATE_SENT);
    }

    /**
     * Returns whether a password, or a mechanism that sends one, may be sent
     * now: only over TLS, unless the application has said otherwise. SCRAM
     * proves knowledge of the password without sending it. Reports the
     * refusal to the handler if not.
     */
    private boolean mayAuthenticate(String mechanism) {
        boolean scram = mechanism != null
                && mechanism.toUpperCase(java.util.Locale.ROOT).startsWith("SCRAM-");
        if (scram || allowCleartextAuth || (endpoint != null && endpoint.isSecure())) {
            return true;
        }
        handler.onError(new IOException("refusing to send credentials without TLS"));
        return false;
    }

    // RFC 7628 OAUTHBEARER / Google XOAUTH2 over AUTHENTICATE
    @Override
    public void authenticateWithAccessToken(String mechanism, String account,
                                            String accessToken,
                                            AuthReplyHandler callback) {
        String name = mechanism;
        if (name == null) {
            name = SaslUtils.selectOAuthMechanism(capabilities);
        }
        SaslClientMechanism sasl = null;
        if (name != null) {
            String upper = name.toUpperCase();
            if ("XOAUTH2".equals(upper) || "OAUTHBEARER".equals(upper)) {
                sasl = SaslUtils.createClient(upper, account, accessToken,
                        null);
            }
        }
        if (sasl == null) {
            callback.handleAuthFailed(this,
                    "No OAuth SASL mechanism offered by server");
            return;
        }
        byte[] initial;
        try {
            initial = sasl.evaluateChallenge(new byte[0]);
        } catch (IOException e) {
            callback.handleAuthFailed(this, e.getMessage());
            return;
        }
        authenticate(sasl.getMechanismName(), initial,
                new OAuthAuthReplyHandler(sasl, callback));
    }

    // Acknowledges the error challenge on behalf of the application
    private static final class OAuthAuthReplyHandler
            implements AuthReplyHandler {
        private final SaslClientMechanism sasl;
        private final AuthReplyHandler delegate;

        OAuthAuthReplyHandler(SaslClientMechanism sasl,
                              AuthReplyHandler delegate) {
            this.sasl = sasl;
            this.delegate = delegate;
        }

        @Override
        public void handleAuthSuccess(ClientAuthenticatedState session,
                                      List<String> capabilities) {
            delegate.handleAuthSuccess(session, capabilities);
        }

        @Override
        public void handleChallenge(byte[] challenge,
                                    ClientAuthExchange exchange) {
            byte[] ack;
            try {
                ack = sasl.evaluateChallenge(challenge);
            } catch (IOException e) {
                ack = new byte[0];
            }
            exchange.respond(ack, this);
        }

        @Override
        public void handleAuthFailed(ClientNotAuthenticatedState auth,
                                     String message) {
            delegate.handleAuthFailed(auth, message);
        }

        @Override
        public void handleServiceClosing(String message) {
            delegate.handleServiceClosing(message);
        }
    }

    // RFC 9051 section 6.2.1 — STARTTLS command
    @Override
    public void starttls(StarttlsReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("STARTTLS", ImapState.STARTTLS_SENT);
    }

    // RFC 9051 section 6.1.3 — LOGOUT command
    @Override
    public void logout() {
        sendTaggedCommand("LOGOUT", ImapState.LOGOUT_SENT);
    }

    // ── ClientPostStarttls ──
    // capability, login, authenticate, logout already defined above

    // ── ClientAuthExchange ──

    @Override
    public void respond(byte[] response,
                        AuthReplyHandler callback) {
        this.currentCallback = callback;
        String encoded = Base64.getEncoder().encodeToString(response);
        sendRawLine(encoded, ImapState.AUTHENTICATE_SENT);
    }

    @Override
    public void abort(AuthAbortHandler callback) {
        this.currentCallback = callback;
        sendRawLine("*", ImapState.AUTH_ABORT_SENT);
    }

    // ── ClientAuthenticatedState (RFC 9051 section 6.3) ──

    // RFC 9051 section 6.3.1 — SELECT command
    @Override
    public void select(String mailbox,
                       SelectReplyHandler callback) {
        this.currentCallback = callback;
        pendingMailboxInfo = new MailboxInfo();
        sendTaggedCommand("SELECT " + quoteString(mailbox),
                ImapState.SELECT_SENT);
    }

    // RFC 9051 section 6.3.2 — EXAMINE command
    @Override
    public void examine(String mailbox,
                        SelectReplyHandler callback) {
        this.currentCallback = callback;
        pendingMailboxInfo = new MailboxInfo();
        sendTaggedCommand("EXAMINE " + quoteString(mailbox),
                ImapState.EXAMINE_SENT);
    }

    // RFC 9051 section 6.3.3 — CREATE command
    @Override
    public void create(String mailbox,
                       MailboxReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("CREATE " + quoteString(mailbox),
                ImapState.CREATE_SENT);
    }

    // RFC 9051 section 6.3.4 — DELETE command
    @Override
    public void delete(String mailbox,
                       MailboxReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("DELETE " + quoteString(mailbox),
                ImapState.DELETE_SENT);
    }

    // RFC 9051 section 6.3.5 — RENAME command
    @Override
    public void rename(String from, String to,
                       MailboxReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("RENAME " + quoteString(from) + " "
                + quoteString(to), ImapState.RENAME_SENT);
    }

    // RFC 9051 section 6.3.6 — SUBSCRIBE command
    @Override
    public void subscribe(String mailbox,
                          MailboxReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("SUBSCRIBE " + quoteString(mailbox),
                ImapState.SUBSCRIBE_SENT);
    }

    // RFC 9051 section 6.3.7 — UNSUBSCRIBE command
    @Override
    public void unsubscribe(String mailbox,
                            MailboxReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("UNSUBSCRIBE " + quoteString(mailbox),
                ImapState.UNSUBSCRIBE_SENT);
    }

    // RFC 9051 section 6.3.8 — LIST command
    @Override
    public void list(String reference, String pattern,
                     ListReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("LIST " + quoteString(reference) + " "
                + quoteString(pattern), ImapState.LIST_SENT);
    }

    // RFC 9051 section 6.3.9 — LSUB command (deprecated)
    @Override
    public void lsub(String reference, String pattern,
                     ListReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("LSUB " + quoteString(reference) + " "
                + quoteString(pattern), ImapState.LSUB_SENT);
    }

    // RFC 9051 section 6.3.11 — STATUS command
    @Override
    public void status(String mailbox, String[] items,
                       StatusReplyHandler callback) {
        this.currentCallback = callback;
        resetStatusData();
        StringBuilder cmd = new StringBuilder("STATUS ");
        cmd.append(quoteString(mailbox));
        cmd.append(" (");
        for (int i = 0; i < items.length; i++) {
            if (i > 0) {
                cmd.append(' ');
            }
            cmd.append(items[i]);
        }
        cmd.append(')');
        sendTaggedCommand(cmd.toString(), ImapState.STATUS_SENT);
    }

    // RFC 2342 — NAMESPACE command
    @Override
    public void namespace(NamespaceReplyHandler callback) {
        this.currentCallback = callback;
        namespacePersonal = null;
        namespacePersonalDelimiter = null;
        sendTaggedCommand("NAMESPACE", ImapState.NAMESPACE_SENT);
    }

    // RFC 9208 — GETQUOTA command
    @Override
    public void getQuota(String quotaRoot,
                         QuotaReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("GETQUOTA " + quoteString(quotaRoot),
                ImapState.GETQUOTA_SENT);
    }

    // RFC 9208 — GETQUOTAROOT command
    @Override
    public void getQuotaRoot(String mailbox,
                             QuotaReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("GETQUOTAROOT " + quoteString(mailbox),
                ImapState.GETQUOTAROOT_SENT);
    }

    // RFC 9051 section 6.3.12 — APPEND command
    @Override
    public void append(String mailbox, String[] flags, String date,
                       long size, AppendReplyHandler callback) {
        this.currentCallback = callback;
        StringBuilder cmd = new StringBuilder("APPEND ");
        cmd.append(quoteString(mailbox));
        if (flags != null && flags.length > 0) {
            cmd.append(" (");
            for (int i = 0; i < flags.length; i++) {
                if (i > 0) {
                    cmd.append(' ');
                }
                cmd.append(flags[i]);
            }
            cmd.append(')');
        }
        if (date != null) {
            cmd.append(" \"").append(date).append('"');
        }
        cmd.append(" {").append(size).append('}');
        sendTaggedCommand(cmd.toString(), ImapState.APPEND_SENT);
    }

    // RFC 2177 — IDLE command
    @Override
    public void idle(IdleEventHandler callback) {
        this.currentCallback = callback;
        this.idleEventHandler = callback;
        sendTaggedCommand("IDLE", ImapState.IDLE_SENT);
    }

    // RFC 9051 section 6.1.2 — NOOP command
    @Override
    public void noop(NoopReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("NOOP", ImapState.NOOP_SENT);
    }

    // RFC 4978 — COMPRESS DEFLATE
    @Override
    public void compress(CompressReplyHandler callback) {
        if (deflateLayer != null) {
            callback.handleError(this,
                    L10N.getString("imap.err.compress_active"));
            return;
        }
        this.currentCallback = callback;
        sendTaggedCommand("COMPRESS DEFLATE", ImapState.COMPRESS_SENT);
    }

    /**
     * Returns whether RFC 4978 DEFLATE is active on this connection.
     *
     * @return true after a successful {@link #compress(CompressReplyHandler)}
     */
    public boolean isDeflateActive() {
        return deflateLayer != null;
    }

    /**
     * Returns the tag of the command awaiting a tagged response, or null.
     *
     * @return in-flight command tag
     */
    public String getPendingTag() {
        return currentTag;
    }

    // RFC 5161 / RFC 6855 — ENABLE
    @Override
    public void enable(String[] extensions, EnableReplyHandler callback) {
        if (extensions == null || extensions.length == 0) {
            callback.handleError(this,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        this.currentCallback = callback;
        pendingEnabled.clear();
        StringBuilder cmd = new StringBuilder("ENABLE");
        for (String ext : extensions) {
            cmd.append(' ').append(ext);
        }
        sendTaggedCommand(cmd.toString(), ImapState.ENABLE_SENT);
    }

    // RFC 5465 — NOTIFY
    @Override
    public void notifySet(String notifyArgs, NotifyReplyHandler callback) {
        if (notifyArgs == null || notifyArgs.trim().isEmpty()) {
            callback.handleNotifyError(this,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        this.currentCallback = callback;
        sendTaggedCommand("NOTIFY " + notifyArgs, ImapState.NOTIFY_SENT);
    }

    @Override
    public void notifyNone(NotifyReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("NOTIFY NONE", ImapState.NOTIFY_SENT);
    }

    /**
     * Returns whether RFC 5465 NOTIFY is active on this connection.
     *
     * @return true after ENABLED NOTIFY
     */
    public boolean isNotifyEnabled() {
        return notifyEnabled;
    }

    private final Map<String, String> pendingMetadataEntries =
            new LinkedHashMap<String, String>();
    private String pendingMetadataMailbox;

    @Override
    public void getMetadata(String getArgs, MetadataReplyHandler callback) {
        if (getArgs == null || getArgs.trim().isEmpty()) {
            callback.handleMetadataError(this,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        this.currentCallback = callback;
        pendingMetadataEntries.clear();
        pendingMetadataMailbox = null;
        sendTaggedCommand("GETMETADATA " + getArgs,
                ImapState.GETMETADATA_SENT);
    }

    @Override
    public void setMetadata(String setArgs, MetadataReplyHandler callback) {
        if (setArgs == null || setArgs.trim().isEmpty()) {
            callback.handleMetadataError(this,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        this.currentCallback = callback;
        sendTaggedCommand("SETMETADATA " + setArgs,
                ImapState.SETMETADATA_SENT);
    }

    /**
     * Returns whether RFC 6855 UTF8=ACCEPT is active on this connection.
     *
     * @return true after ENABLED UTF8=ACCEPT
     */
    public boolean isUtf8AcceptEnabled() {
        return utf8AcceptEnabled;
    }

    // ── ClientSelectedState (RFC 9051 section 6.4) ──

    // RFC 9051 section 6.4.1 — CLOSE command
    @Override
    public void close(CloseReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("CLOSE", ImapState.CLOSE_SENT);
    }

    // RFC 9051 section 6.4.2 — UNSELECT command
    @Override
    public void unselect(CloseReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("UNSELECT", ImapState.UNSELECT_SENT);
    }

    // RFC 9051 section 6.4.3 — EXPUNGE command
    @Override
    public void expunge(ExpungeReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("EXPUNGE", ImapState.EXPUNGE_SENT);
    }

    // RFC 9051 section 6.4.4 — SEARCH command
    @Override
    public void search(String criteria,
                       SearchReplyHandler callback) {
        this.currentCallback = callback;
        searchResults.clear();
        sendTaggedCommand("SEARCH " + criteria,
                ImapState.SEARCH_SENT);
    }

    @Override
    public void uidSearch(String criteria,
                          SearchReplyHandler callback) {
        this.currentCallback = callback;
        searchResults.clear();
        sendTaggedCommand("UID SEARCH " + criteria,
                ImapState.SEARCH_SENT);
    }

    // RFC 5256 — SORT and UID SORT
    @Override
    public void sort(String arguments, SearchReplyHandler callback) {
        this.currentCallback = callback;
        searchResults.clear();
        sendTaggedCommand("SORT " + arguments, ImapState.SORT_SENT);
    }

    @Override
    public void uidSort(String arguments, SearchReplyHandler callback) {
        this.currentCallback = callback;
        searchResults.clear();
        sendTaggedCommand("UID SORT " + arguments, ImapState.SORT_SENT);
    }

    @Override
    public void thread(String arguments, ThreadReplyHandler callback) {
        this.currentCallback = callback;
        pendingThreadData = "";
        sendTaggedCommand("THREAD " + arguments, ImapState.THREAD_SENT);
    }

    @Override
    public void uidThread(String arguments, ThreadReplyHandler callback) {
        this.currentCallback = callback;
        pendingThreadData = "";
        sendTaggedCommand("UID THREAD " + arguments, ImapState.THREAD_SENT);
    }

    // RFC 9051 section 6.4.5 — FETCH command
    @Override
    public void fetch(String sequenceSet, String dataItems,
                      FetchReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("FETCH " + sequenceSet + " " + dataItems,
                ImapState.FETCH_SENT);
    }

    @Override
    public void uidFetch(String sequenceSet, String dataItems,
                         FetchReplyHandler callback) {
        this.currentCallback = callback;
        sendTaggedCommand("UID FETCH " + sequenceSet + " " + dataItems,
                ImapState.FETCH_SENT);
    }

    // RFC 9051 section 6.4.6 — STORE command
    @Override
    public void store(String sequenceSet, String action,
                      String[] flags,
                      StoreReplyHandler callback) {
        this.currentCallback = callback;
        StringBuilder cmd = new StringBuilder("STORE ");
        cmd.append(sequenceSet).append(' ').append(action).append(" (");
        for (int i = 0; i < flags.length; i++) {
            if (i > 0) {
                cmd.append(' ');
            }
            cmd.append(flags[i]);
        }
        cmd.append(')');
        sendTaggedCommand(cmd.toString(), ImapState.STORE_SENT);
    }

    @Override
    public void uidStore(String sequenceSet, String action,
                         String[] flags,
                         StoreReplyHandler callback) {
        this.currentCallback = callback;
        StringBuilder cmd = new StringBuilder("UID STORE ");
        cmd.append(sequenceSet).append(' ').append(action).append(" (");
        for (int i = 0; i < flags.length; i++) {
            if (i > 0) {
                cmd.append(' ');
            }
            cmd.append(flags[i]);
        }
        cmd.append(')');
        sendTaggedCommand(cmd.toString(), ImapState.STORE_SENT);
    }

    // RFC 9051 section 6.4.7 — COPY command
    @Override
    public void copy(String sequenceSet, String mailbox,
                     CopyReplyHandler callback) {
        this.currentCallback = callback;
        resetCopyData();
        sendTaggedCommand("COPY " + sequenceSet + " "
                + quoteString(mailbox), ImapState.COPY_SENT);
    }

    @Override
    public void uidCopy(String sequenceSet, String mailbox,
                        CopyReplyHandler callback) {
        this.currentCallback = callback;
        resetCopyData();
        sendTaggedCommand("UID COPY " + sequenceSet + " "
                + quoteString(mailbox), ImapState.COPY_SENT);
    }

    // RFC 6851 — MOVE command
    @Override
    public void move(String sequenceSet, String mailbox,
                     CopyReplyHandler callback) {
        this.currentCallback = callback;
        resetCopyData();
        sendTaggedCommand("MOVE " + sequenceSet + " "
                + quoteString(mailbox), ImapState.MOVE_SENT);
    }

    @Override
    public void uidMove(String sequenceSet, String mailbox,
                        CopyReplyHandler callback) {
        this.currentCallback = callback;
        resetCopyData();
        sendTaggedCommand("UID MOVE " + sequenceSet + " "
                + quoteString(mailbox), ImapState.MOVE_SENT);
    }

    // ── ClientIdleState ──

    @Override
    public void done() {
        sendRawLine("DONE", state);
    }

    // ── ClientAppendState ──

    @Override
    public void writeContent(ByteBuffer data) {
        if (state != ImapState.APPEND_DATA || !isOpen()) {
            return;
        }
        ByteBuffer copy = ByteBuffer.allocate(data.remaining());
        copy.put(data);
        copy.flip();
        sendWireBuffer(copy);
    }

    @Override
    public void onWriteReady(Runnable callback) {
        endpoint.onWriteReady(callback);
    }

    @Override
    public void endAppend() {
        if (state != ImapState.APPEND_DATA || !isOpen()) {
            return;
        }
        sendWireBytes(CRLF.getBytes(StandardCharsets.US_ASCII));
        armTimer();
    }

    // ── Command sending ──

    private void sendTaggedCommand(String command,
                                   ImapState newState) {
        if (!isOpen()) {
            handler.onError(new IOException("Not connected"));
            return;
        }

        if (hasLineBreak(command)) {
            handler.onError(new IOException("line break in command"));
            return;
        }

        // Track whether we were in SELECTED before sending
        wasSelected = (state == ImapState.SELECTED);

        currentTag = tagGenerator.next();
        state = newState;

        String line = currentTag + " " + command + CRLF;
        sendWireBytes(line.getBytes(wireCharset()));
        armTimer();

        if (LOGGER.isLoggable(Level.FINE)) {
            if (command.startsWith("LOGIN ")
                    || command.startsWith("AUTHENTICATE ")) {
                int sp = command.indexOf(' ');
                LOGGER.fine(MessageFormat.format(L10N.getString("debug.sent_imap_command_redacted"), currentTag, command.substring(0, sp + 1)));
            } else {
                LOGGER.fine(MessageFormat.format(L10N.getString("debug.sent_imap_command"), currentTag, command));
            }
        }
    }

    /**
     * Returns whether a command holds a CR, LF or NUL. A command is sent as
     * one line, so one that did would send commands of its own, and what is
     * put in a command is the application's own text: a user name, a
     * mailbox name.
     */
    private static boolean hasLineBreak(String command) {
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) {
                return true;
            }
        }
        return false;
    }

    private void sendRawLine(String line, ImapState newState) {
        if (!isOpen()) {
            handler.onError(new IOException("Not connected"));
            return;
        }

        if (hasLineBreak(line)) {
            handler.onError(new IOException("line break in command"));
            return;
        }

        state = newState;

        sendWireBytes((line + CRLF).getBytes(wireCharset()));
        armTimer();

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("debug.sent_imap_raw_line_redacted"));
        }
    }

    // ── Response handling (RFC 9051 section 7) ──

    // RFC 9051 section 7 — server responses: tagged, untagged, continuation
    private void handleResponseLine(String line) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.received_imap_response"), line));
        }

        try {
            ImapResponse response = ImapResponse.parse(line);
            if (response == null) {
                events().warn("warn.imap_unparseable_response").attr("line", line).emit();
                return;
            }

            if (response.isContinuation()) {
                dispatchContinuation(response);
            } else if (response.isUntagged()) {
                dispatchUntagged(response, line);
            } else if (response.isTagged()) {
                dispatchTagged(response);
            }
        } catch (Exception e) {
            events().warn("warn.imap_error_handling_response").attr("line", line).thrown(e).emit();
            handler.onError(e);
        }
    }

    // ── Continuation dispatch ──

    private void dispatchContinuation(ImapResponse response) {
        switch (state) {
            case AUTHENTICATE_SENT: {
                AuthReplyHandler callback =
                        (AuthReplyHandler) currentCallback;
                String challengeData = response.getMessage();
                byte[] challenge;
                if (challengeData == null
                        || challengeData.isEmpty()) {
                    challenge = new byte[0];
                } else {
                    try {
                        challenge = Base64.getDecoder()
                                .decode(challengeData);
                    } catch (IllegalArgumentException e) {
                        cancelAuthentication(callback);
                        break;
                    }
                }
                callback.handleChallenge(challenge, this);
                break;
            }
            case APPEND_SENT: {
                cancelTimer(); // now waiting for the application's data
                state = ImapState.APPEND_DATA;
                AppendReplyHandler callback =
                        (AppendReplyHandler) currentCallback;
                callback.handleReadyForData(this);
                break;
            }
            case IDLE_SENT: {
                cancelTimer(); // idling may last as long as the server likes
                state = ImapState.IDLE_ACTIVE;
                IdleEventHandler callback =
                        (IdleEventHandler) currentCallback;
                callback.handleIdleStarted(this);
                break;
            }
            default:
                events().warn("warn.imap_unexpected_continuation")
                        .attr("state", String.valueOf(state))
                        .attr("response", String.valueOf(response)).emit();
        }
    }

    /**
     * Cancels an exchange whose challenge cannot be read (RFC 9051 section
     * 6.2.2) and reports the login as failed once the server has answered.
     */
    private void cancelAuthentication(final AuthReplyHandler callback) {
        events().warn("warn.imap_bad_challenge").emit();
        abort(new AuthAbortHandler() {
            @Override
            public void handleAborted(ClientNotAuthenticatedState auth) {
                callback.handleAuthFailed(auth,
                        L10N.getString("err.imap_bad_challenge"));
            }

            @Override
            public void handleServiceClosing(String message) {
                callback.handleServiceClosing(message);
            }
        });
    }

    // ── Untagged dispatch ──

    private void dispatchUntagged(ImapResponse response,
                                  String rawLine) {
        String msg = response.getMessage();
        if (msg == null) {
            return;
        }

        if (state == ImapState.CONNECTING) {
            dispatchGreeting(response);
            return;
        }

        if (response.getStatus() != null) {
            dispatchUntaggedStatus(response);
            return;
        }

        String upper = msg.toUpperCase();

        if (upper.startsWith("CAPABILITY ")) {
            parseCapabilities(msg.substring(11));
            return;
        }

        if (upper.startsWith("BYE ")) {
            dispatchBye(msg.substring(4));
            return;
        }

        // Numeric untagged responses: * n TYPE ...
        int sp = msg.indexOf(' ');
        if (sp > 0) {
            try {
                int number = Integer.parseInt(msg.substring(0, sp));
                String rest = msg.substring(sp + 1);
                dispatchNumericUntagged(number, rest, rawLine);
                return;
            } catch (NumberFormatException e) {
                // Not numeric, fall through
            }
        }

        // Command-specific untagged data
        if (upper.startsWith("LIST ") || upper.startsWith("LSUB ")) {
            dispatchListLine(msg);
            return;
        }

        if (upper.startsWith("STATUS ")) {
            dispatchStatusLine(msg.substring(7));
            return;
        }

        if (upper.startsWith("SEARCH")) {
            dispatchSearchLine(msg);
            return;
        }

        if (upper.startsWith("SORT")) {
            dispatchSortLine(msg);
            return;
        }

        if (upper.startsWith("THREAD")) {
            dispatchThreadLine(msg);
            return;
        }

        if (upper.startsWith("NAMESPACE ")) {
            dispatchNamespaceLine(msg.substring(10));
            return;
        }

        // RFC 9208 — QUOTA / QUOTAROOT untagged responses
        if (upper.startsWith("QUOTA ")) {
            dispatchQuotaLine(msg.substring(6));
            return;
        }
        if (upper.startsWith("QUOTAROOT ")) {
            dispatchQuotaRootLine(msg.substring(10));
            return;
        }

        if (upper.startsWith("METADATA ")) {
            if (state == ImapState.GETMETADATA_SENT) {
                parseMetadataResponse(msg.substring(9));
            }
            return;
        }

        if (upper.startsWith("ENABLED ")) {
            if (state == ImapState.ENABLE_SENT) {
                String[] tokens = Tokens.split(msg.substring(8));
                for (String token : tokens) {
                    pendingEnabled.add(token);
                }
            }
            return;
        }

        if (upper.startsWith("FLAGS ")) {
            if (pendingMailboxInfo != null) {
                pendingMailboxInfo.setFlags(
                        parseFlags(msg.substring(6)));
            }
            return;
        }

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.unhandled_untagged_response"), msg));
        }
    }

    // RFC 9051 section 7.1 — server greeting (OK, PREAUTH, BYE)
    private void dispatchGreeting(ImapResponse response) {
        String msg = response.getMessage();

        if (response.getStatus() == ImapResponse.Status.OK) {
            state = ImapState.NOT_AUTHENTICATED;
            List<String> preAuthCapabilities =
                    new ArrayList<String>();
            String code = response.getResponseCode();
            if (code != null
                    && code.toUpperCase().startsWith("CAPABILITY ")) {
                parseCapabilities(code.substring(11));
                preAuthCapabilities.addAll(capabilities);
            }
            handler.onConnected(endpoint);
            handler.handleGreeting(this, msg != null ? msg : "",
                    preAuthCapabilities);
        } else if (response.getStatus() == null
                && msg != null
                && msg.toUpperCase().startsWith("PREAUTH ")) {
            if (!allowCleartextAuth && !endpoint.isSecure()) {
                // Anyone able to alter the stream could say PREAUTH and have
                // the application act as if it were logged in to this server
                failServer("refusing a PREAUTH greeting without TLS");
                return;
            }
            state = ImapState.AUTHENTICATED;
            handler.onConnected(endpoint);
            handler.handlePreAuthenticated(this,
                    msg.substring(8));
        } else {
            state = ImapState.ERROR;
            handler.handleServiceUnavailable(
                    msg != null ? msg : "");
            close();
        }
    }

    private void dispatchUntaggedStatus(ImapResponse response) {
        String code = response.getResponseCode();
        if (code == null) {
            return;
        }
        String upperCode = code.toUpperCase();

        if (pendingMailboxInfo != null) {
            if (upperCode.startsWith("PERMANENTFLAGS ")) {
                pendingMailboxInfo.setPermanentFlags(
                        parseFlags(code.substring(15)));
            } else if (upperCode.startsWith("UIDVALIDITY ")) {
                try {
                    pendingMailboxInfo.setUidValidity(
                            Long.parseLong(code.substring(12).trim()));
                } catch (NumberFormatException e) {
                    // ignore
                }
            } else if (upperCode.startsWith("UIDNEXT ")) {
                try {
                    pendingMailboxInfo.setUidNext(
                            Long.parseLong(code.substring(8).trim()));
                } catch (NumberFormatException e) {
                    // ignore
                }
            } else if (upperCode.startsWith("UNSEEN ")) {
                try {
                    pendingMailboxInfo.setUnseen(
                            Integer.parseInt(code.substring(7).trim()));
                } catch (NumberFormatException e) {
                    // ignore
                }
            } else if (upperCode.startsWith("MAILBOXID ")) {
                // RFC 8474: "MAILBOXID (<objectid>)"
                String rest = code.substring(10).trim();
                if (rest.startsWith("(") && rest.endsWith(")")) {
                    pendingMailboxInfo.setMailboxId(
                            rest.substring(1, rest.length() - 1));
                }
            }
        }

        if (upperCode.startsWith("READ-WRITE")
                && pendingMailboxInfo != null) {
            pendingMailboxInfo.setReadWrite(true);
        } else if (upperCode.startsWith("READ-ONLY")
                && pendingMailboxInfo != null) {
            pendingMailboxInfo.setReadWrite(false);
        }
    }

    private void dispatchBye(String message) {
        if (state != ImapState.LOGOUT_SENT
                && state != ImapState.CLOSED) {
            if (currentCallback != null) {
                fireServiceClosing(message);
            }
            close();
        }
    }

    private void dispatchNumericUntagged(int number, String rest,
                                         String rawLine) {
        String upper = rest.toUpperCase();

        if (upper.startsWith("EXISTS")) {
            if (pendingMailboxInfo != null) {
                pendingMailboxInfo.setExists(number);
            } else if (state == ImapState.IDLE_ACTIVE
                    && idleEventHandler != null) {
                idleEventHandler.handleExists(number);
            } else if (mailboxEventListener != null) {
                mailboxEventListener.onExists(number);
            }
            return;
        }

        if (upper.startsWith("RECENT")) {
            if (pendingMailboxInfo != null) {
                pendingMailboxInfo.setRecent(number);
            } else if (state == ImapState.IDLE_ACTIVE
                    && idleEventHandler != null) {
                idleEventHandler.handleRecent(number);
            } else if (mailboxEventListener != null) {
                mailboxEventListener.onRecent(number);
            }
            return;
        }

        if (upper.startsWith("EXPUNGE")) {
            if (state == ImapState.EXPUNGE_SENT
                    && currentCallback
                    instanceof ExpungeReplyHandler) {
                ((ExpungeReplyHandler) currentCallback)
                        .handleExpunged(number);
            } else if (state == ImapState.IDLE_ACTIVE
                    && idleEventHandler != null) {
                idleEventHandler.handleExpunge(number);
            } else if (mailboxEventListener != null) {
                mailboxEventListener.onExpunge(number);
            }
            return;
        }

        if (upper.startsWith("FETCH ")) {
            dispatchFetchLine(number, rest.substring(6), rawLine);
            return;
        }
    }

    // ── FETCH parsing ──

    private void dispatchFetchLine(int messageNumber, String data,
                                   String rawLine) {
        if (state == ImapState.STORE_SENT
                && currentCallback
                instanceof StoreReplyHandler) {
            String[] flags = parseFetchFlags(data);
            if (flags != null) {
                ((StoreReplyHandler) currentCallback)
                        .handleStoreResponse(messageNumber, flags);
            }
            return;
        }

        if (state == ImapState.IDLE_ACTIVE
                && idleEventHandler != null) {
            String[] flags = parseFetchFlags(data);
            if (flags != null) {
                idleEventHandler.handleFlagsUpdate(
                        messageNumber, flags);
            }
            return;
        }

        if (!(currentCallback instanceof FetchReplyHandler)) {
            if (mailboxEventListener != null) {
                String[] flags = parseFetchFlags(data);
                if (flags != null) {
                    mailboxEventListener.onFlagsUpdate(
                            messageNumber, flags);
                }
            }
            return;
        }

        FetchReplyHandler callback =
                (FetchReplyHandler) currentCallback;
        fetchMessageNumber = messageNumber;
        fetchData = new FetchData();
        parseFetchData(data, fetchData);
        callback.handleFetchResponse(messageNumber, fetchData);

        long literalSize = ImapResponse.parseLiteralSize(rawLine);
        if (literalSize > 0) {
            fetchLiteralSection = parseFetchBodySection(data);
            callback.handleFetchLiteralBegin(
                    messageNumber, fetchLiteralSection, literalSize);
            state = ImapState.FETCH_LITERAL;
            literalTracker = new LiteralTracker(literalSize, this);
        }
    }

    private String[] parseFetchFlags(String data) {
        String upper = data.toUpperCase();
        int fi = upper.indexOf("FLAGS ");
        if (fi < 0) {
            return null;
        }
        int start = data.indexOf('(', fi);
        int end = data.indexOf(')', start);
        if (start >= 0 && end > start) {
            return parseFlags(data.substring(start, end + 1));
        }
        return null;
    }

    private void parseFetchData(String data, FetchData fd) {
        String upper = data.toUpperCase();

        String[] flags = parseFetchFlags(data);
        if (flags != null) {
            fd.setFlags(flags);
        }

        int uidIdx = upper.indexOf("UID ");
        if (uidIdx >= 0) {
            String uidStr = extractToken(data, uidIdx + 4);
            try {
                fd.setUid(Long.parseLong(uidStr));
            } catch (NumberFormatException e) {
                // ignore
            }
        }

        int sizeIdx = upper.indexOf("RFC822.SIZE ");
        if (sizeIdx >= 0) {
            String sizeStr = extractToken(data, sizeIdx + 12);
            try {
                fd.setSize(Long.parseLong(sizeStr));
            } catch (NumberFormatException e) {
                // ignore
            }
        }

        int dateIdx = upper.indexOf("INTERNALDATE ");
        if (dateIdx >= 0) {
            int q1 = data.indexOf('"', dateIdx + 13);
            int q2 = data.indexOf('"', q1 + 1);
            if (q1 >= 0 && q2 > q1) {
                fd.setInternalDate(data.substring(q1 + 1, q2));
            }
        }

        int envIdx = upper.indexOf("ENVELOPE ");
        if (envIdx >= 0) {
            fd.setEnvelope(parseEnvelope(data, envIdx + 9));
        }

        // RFC 8474: "EMAILID (<objectid>)"
        int emailIdIdx = upper.indexOf("EMAILID ");
        if (emailIdIdx >= 0) {
            int open = data.indexOf('(', emailIdIdx + 8);
            int close = open >= 0 ? data.indexOf(')', open + 1) : -1;
            if (open >= 0 && close > open) {
                fd.setEmailId(data.substring(open + 1, close));
            }
        }
    }

    private String parseFetchBodySection(String data) {
        String upper = data.toUpperCase();
        int bodyIdx = upper.indexOf("BODY[");
        if (bodyIdx >= 0) {
            int end = data.indexOf(']', bodyIdx + 5);
            if (end >= 0) {
                return data.substring(bodyIdx + 5, end);
            }
        }
        return "";
    }

    private FetchData.Envelope parseEnvelope(String data, int start) {
        FetchData.Envelope env = new FetchData.Envelope();
        int pos = data.indexOf('(', start);
        if (pos < 0) {
            return env;
        }
        pos++;

        String[] fields = extractQuotedFields(data, pos, 10);
        if (fields.length > 0) {
            env.setDate(nilToNull(fields[0]));
        }
        if (fields.length > 1) {
            env.setSubject(nilToNull(fields[1]));
        }
        if (fields.length > 2) {
            env.setFrom(nilToNull(fields[2]));
        }
        if (fields.length > 3) {
            env.setSender(nilToNull(fields[3]));
        }
        if (fields.length > 4) {
            env.setReplyTo(nilToNull(fields[4]));
        }
        if (fields.length > 5) {
            env.setTo(nilToNull(fields[5]));
        }
        if (fields.length > 6) {
            env.setCc(nilToNull(fields[6]));
        }
        if (fields.length > 7) {
            env.setBcc(nilToNull(fields[7]));
        }
        if (fields.length > 8) {
            env.setInReplyTo(nilToNull(fields[8]));
        }
        if (fields.length > 9) {
            env.setMessageId(nilToNull(fields[9]));
        }
        return env;
    }

    private String nilToNull(String value) {
        if (value == null || "NIL".equalsIgnoreCase(value)) {
            return null;
        }
        return value;
    }

    // ── LIST/LSUB parsing ──

    private void dispatchListLine(String msg) {
        if (!(currentCallback instanceof ListReplyHandler)) {
            return;
        }
        ListReplyHandler callback =
                (ListReplyHandler) currentCallback;

        // Format: LIST (\Attributes) "delimiter" "name"
        String data = msg.substring(msg.indexOf(' ') + 1);

        String attributes = "";
        int attrStart = data.indexOf('(');
        int attrEnd = data.indexOf(')', attrStart);
        if (attrStart >= 0 && attrEnd > attrStart) {
            attributes = data.substring(attrStart + 1, attrEnd);
            data = data.substring(attrEnd + 1).trim();
        }

        // delimiter and name
        String delimiter = "";
        String name = "";
        int sp = data.indexOf(' ');
        if (sp >= 0) {
            delimiter = unquote(data.substring(0, sp).trim());
            name = unquote(data.substring(sp + 1).trim());
        }

        callback.handleListEntry(attributes, delimiter, name);
    }

    // ── STATUS parsing ──

    private void dispatchStatusLine(String msg) {
        // Format: "mailbox" (MESSAGES n RECENT n ...)
        int parenStart = msg.indexOf('(');
        if (parenStart < 0) {
            return;
        }
        statusMailbox = unquote(msg.substring(0, parenStart).trim());
        String items = msg.substring(parenStart + 1,
                msg.lastIndexOf(')'));
        parseStatusItems(items);
        if (state != ImapState.STATUS_SENT && mailboxEventListener != null) {
            mailboxEventListener.onMailboxStatus(statusMailbox,
                    statusMessages, statusUidNext);
        }
    }

    private void parseStatusItems(String items) {
        String[] tokens = Tokens.split(items);
        for (int i = 0; i < tokens.length - 1; i += 2) {
            String key = tokens[i].toUpperCase();
            String val = tokens[i + 1];
            try {
                switch (key) {
                    case "MESSAGES":
                        statusMessages = Integer.parseInt(val);
                        break;
                    case "RECENT":
                        statusRecent = Integer.parseInt(val);
                        break;
                    case "UIDNEXT":
                        statusUidNext = Long.parseLong(val);
                        break;
                    case "UIDVALIDITY":
                        statusUidValidity = Long.parseLong(val);
                        break;
                    case "UNSEEN":
                        statusUnseen = Integer.parseInt(val);
                        break;
                    case "MAILBOXID":
                        // RFC 8474: value is "(<objectid>)"
                        if (val.startsWith("(") && val.endsWith(")")) {
                            statusMailboxId = val.substring(1, val.length() - 1);
                        }
                        break;
                    default:
                        break;
                }
            } catch (NumberFormatException e) {
                // ignore
            }
        }
    }

    private void resetStatusData() {
        statusMailbox = null;
        statusMessages = 0;
        statusRecent = 0;
        statusUidNext = 0;
        statusUidValidity = 0;
        statusUnseen = 0;
        statusMailboxId = null;
    }

    // ── SEARCH parsing ──

    private void dispatchSortLine(String msg) {
        String data = msg.length() > 4 ? msg.substring(4).trim() : "";
        accumulateSearchNumbers(data);
    }

    private void dispatchThreadLine(String msg) {
        pendingThreadData = msg.length() > 6 ? msg.substring(6).trim() : "";
    }

    private void dispatchSearchLine(String msg) {
        // Format: SEARCH 1 2 3 4 or just SEARCH (empty result)
        String data = msg.length() > 6 ? msg.substring(7).trim() : "";
        accumulateSearchNumbers(data);
    }

    private void accumulateSearchNumbers(String data) {
        if (!data.isEmpty()) {
            String[] tokens = Tokens.split(data);
            for (String token : tokens) {
                try {
                    searchResults.add(Long.parseLong(token));
                } catch (NumberFormatException e) {
                    // ignore
                }
            }
        }
    }

    // ── NAMESPACE parsing ──

    private void dispatchNamespaceLine(String data) {
        // Simplified: extract first namespace entry
        // Format: (("prefix" "delimiter")) NIL NIL
        int pos = data.indexOf("((");
        if (pos >= 0) {
            int start = pos + 2;
            String[] fields = extractQuotedFields(data, start, 2);
            if (fields.length > 0) {
                namespacePersonal = nilToNull(fields[0]);
            }
            if (fields.length > 1) {
                namespacePersonalDelimiter = nilToNull(fields[1]);
            }
        }
    }

    // ── QUOTA / QUOTAROOT parsing (RFC 9208) ──

    private void dispatchQuotaLine(String data) {
        // Format: quotaroot (resource usage limit ...)
        // e.g.  "" (STORAGE 10 512)
        if (!(currentCallback instanceof QuotaReplyHandler)) {
            return;
        }
        QuotaReplyHandler cb =
                (QuotaReplyHandler) currentCallback;
        int parenStart = data.indexOf('(');
        if (parenStart < 0) {
            return;
        }
        String quotaRoot = unquote(data.substring(0, parenStart).trim());
        String resources = data.substring(parenStart + 1,
                data.lastIndexOf(')'));
        String[] tokens = Tokens.split(resources);
        // triplets: resourceName usage limit
        int max = tokens.length - 2;
        for (int i = 0; i < max; i += 3) {
            String resourceName = tokens[i];
            long usage = Long.parseLong(tokens[i + 1]);
            long limit = Long.parseLong(tokens[i + 2]);
            cb.handleQuota(quotaRoot, resourceName, usage, limit);
        }
    }

    private void dispatchQuotaRootLine(String data) {
        // Format: mailbox quotaroot1 quotaroot2 ...
        // e.g.  INBOX ""
        if (!(currentCallback instanceof QuotaReplyHandler)) {
            return;
        }
        QuotaReplyHandler cb =
                (QuotaReplyHandler) currentCallback;
        String[] parts = splitQuotedArgs(data);
        if (parts.length >= 1) {
            String mailbox = unquote(parts[0]);
            String[] roots = new String[parts.length - 1];
            for (int i = 1; i < parts.length; i++) {
                roots[i - 1] = unquote(parts[i]);
            }
            cb.handleQuotaRoot(mailbox, roots);
        }
    }

    private static String[] splitQuotedArgs(String s) {
        List<String> parts = new ArrayList<>();
        int len = s.length();
        int i = 0;
        while (i < len) {
            while (i < len && s.charAt(i) == ' ') {
                i++;
            }
            if (i >= len) {
                break;
            }
            if (s.charAt(i) == '"') {
                int end = s.indexOf('"', i + 1);
                if (end < 0) {
                    // unterminated quoted string: take the rest
                    parts.add(s.substring(i));
                    i = len;
                } else {
                    parts.add(s.substring(i, end + 1));
                    i = end + 1;
                }
            } else {
                int end = s.indexOf(' ', i);
                if (end < 0) {
                    end = len;
                }
                parts.add(s.substring(i, end));
                i = end;
            }
        }
        return parts.toArray(new String[0]);
    }

    // ── Tagged dispatch ──

    private void dispatchTagged(ImapResponse response) {
        if (currentTag == null
                || !currentTag.equals(response.getTag())) {
            events().warn("warn.imap_tag_mismatch")
                    .attr("current_tag", currentTag)
                    .attr("tag", response.getTag()).emit();
            return;
        }

        cancelTimer();
        if (state == ImapState.CLOSED
                || state == ImapState.DISCONNECTED) {
            return;
        }

        switch (state) {
            case CAPABILITY_SENT:
                dispatchCapabilityComplete(response);
                break;
            case LOGIN_SENT:
                dispatchLoginComplete(response);
                break;
            case AUTHENTICATE_SENT:
                dispatchAuthenticateComplete(response);
                break;
            case AUTH_ABORT_SENT:
                dispatchAuthAbortComplete(response);
                break;
            case STARTTLS_SENT:
                dispatchStarttlsComplete(response);
                break;
            case SELECT_SENT:
            case EXAMINE_SENT:
                dispatchSelectComplete(response);
                break;
            case CREATE_SENT:
            case DELETE_SENT:
            case RENAME_SENT:
            case SUBSCRIBE_SENT:
            case UNSUBSCRIBE_SENT:
                dispatchMailboxComplete(response);
                break;
            case LIST_SENT:
            case LSUB_SENT:
                dispatchListComplete(response);
                break;
            case STATUS_SENT:
                dispatchStatusComplete(response);
                break;
            case NAMESPACE_SENT:
                dispatchNamespaceComplete(response);
                break;
            case GETQUOTA_SENT:
            case GETQUOTAROOT_SENT:
                dispatchQuotaComplete(response);
                break;
            case APPEND_DATA:
                dispatchAppendComplete(response);
                break;
            case IDLE_ACTIVE:
                dispatchIdleComplete(response);
                break;
            case CLOSE_SENT:
            case UNSELECT_SENT:
                dispatchCloseComplete(response);
                break;
            case EXPUNGE_SENT:
                dispatchExpungeComplete(response);
                break;
            case SEARCH_SENT:
            case SORT_SENT:
                dispatchSearchComplete(response);
                break;
            case THREAD_SENT:
                dispatchThreadComplete(response);
                break;
            case FETCH_SENT:
                dispatchFetchComplete(response);
                break;
            case STORE_SENT:
                dispatchStoreComplete(response);
                break;
            case COPY_SENT:
            case MOVE_SENT:
                dispatchCopyComplete(response);
                break;
            case NOOP_SENT:
                dispatchNoopComplete(response);
                break;
            case COMPRESS_SENT:
                dispatchCompressComplete(response);
                break;
            case ENABLE_SENT:
                dispatchEnableComplete(response);
                break;
            case NOTIFY_SENT:
                dispatchNotifyComplete(response);
                break;
            case GETMETADATA_SENT:
                dispatchGetMetadataComplete(response);
                break;
            case SETMETADATA_SENT:
                dispatchSetMetadataComplete(response);
                break;
            case LOGOUT_SENT:
                state = ImapState.CLOSED;
                close();
                break;
            default:
                events().warn("warn.imap_unexpected_tagged_response")
                        .attr("state", String.valueOf(state))
                        .attr("response", String.valueOf(response)).emit();
        }
    }

    // ── Tagged completion handlers ──

    private void dispatchCapabilityComplete(ImapResponse response) {
        CapabilityReplyHandler callback =
                (CapabilityReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleCapabilities(this,
                    new ArrayList<String>(capabilities));
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchLoginComplete(ImapResponse response) {
        LoginReplyHandler callback =
                (LoginReplyHandler) currentCallback;
        currentCallback = null;

        if (response.isOk()) {
            state = ImapState.AUTHENTICATED;
            List<String> loginCapabilities =
                    new ArrayList<String>();
            String code = response.getResponseCode();
            if (code != null
                    && code.toUpperCase()
                            .startsWith("CAPABILITY ")) {
                parseCapabilities(code.substring(11));
                loginCapabilities.addAll(capabilities);
            }
            callback.handleAuthenticated(this, loginCapabilities);
        } else {
            state = ImapState.NOT_AUTHENTICATED;
            callback.handleAuthFailed(this, response.getMessage());
        }
    }

    private void dispatchAuthenticateComplete(
            ImapResponse response) {
        AuthReplyHandler callback =
                (AuthReplyHandler) currentCallback;
        currentCallback = null;

        if (response.isOk()) {
            state = ImapState.AUTHENTICATED;
            List<String> authCapabilities =
                    new ArrayList<String>();
            String code = response.getResponseCode();
            if (code != null
                    && code.toUpperCase()
                            .startsWith("CAPABILITY ")) {
                parseCapabilities(code.substring(11));
                authCapabilities.addAll(capabilities);
            }
            callback.handleAuthSuccess(this, authCapabilities);
        } else {
            state = ImapState.NOT_AUTHENTICATED;
            callback.handleAuthFailed(this, response.getMessage());
        }
    }

    private void dispatchAuthAbortComplete(ImapResponse response) {
        AuthAbortHandler callback =
                (AuthAbortHandler) currentCallback;
        currentCallback = null;
        state = ImapState.NOT_AUTHENTICATED;
        callback.handleAborted(this);
    }

    private void dispatchStarttlsComplete(ImapResponse response) {
        if (response.isOk()) {
            try {
                endpoint.startTLS();
            } catch (IOException e) {
                StarttlsReplyHandler callback =
                        (StarttlsReplyHandler) currentCallback;
                currentCallback = null;
                state = ImapState.NOT_AUTHENTICATED;
                callback.handlePermanentFailure(e.getMessage());
            }
        } else if (response.isBad()) {
            StarttlsReplyHandler callback =
                    (StarttlsReplyHandler) currentCallback;
            currentCallback = null;
            state = ImapState.ERROR;
            callback.handlePermanentFailure(response.getMessage());
        } else {
            StarttlsReplyHandler callback =
                    (StarttlsReplyHandler) currentCallback;
            currentCallback = null;
            state = ImapState.NOT_AUTHENTICATED;
            callback.handleTlsUnavailable(this);
        }
    }

    private void dispatchSelectComplete(ImapResponse response) {
        SelectReplyHandler callback =
                (SelectReplyHandler) currentCallback;
        currentCallback = null;
        MailboxInfo info = pendingMailboxInfo;
        pendingMailboxInfo = null;

        if (response.isOk()) {
            String code = response.getResponseCode();
            if (code != null && info != null) {
                if (code.toUpperCase().startsWith("READ-WRITE")) {
                    info.setReadWrite(true);
                } else if (code.toUpperCase()
                        .startsWith("READ-ONLY")) {
                    info.setReadWrite(false);
                }
            }
            state = ImapState.SELECTED;
            callback.handleSelected(this, info);
        } else {
            state = ImapState.AUTHENTICATED;
            callback.handleFailed(this, response.getMessage());
        }
    }

    private void dispatchMailboxComplete(ImapResponse response) {
        MailboxReplyHandler callback =
                (MailboxReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleOk(this);
        } else {
            callback.handleNo(this, response.getMessage());
        }
    }

    private void dispatchListComplete(ImapResponse response) {
        ListReplyHandler callback =
                (ListReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleListComplete(this);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchStatusComplete(ImapResponse response) {
        StatusReplyHandler callback =
                (StatusReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleStatus(this, statusMailbox,
                    statusMessages, statusRecent, statusUidNext,
                    statusUidValidity, statusUnseen, statusMailboxId);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchNamespaceComplete(ImapResponse response) {
        NamespaceReplyHandler callback =
                (NamespaceReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleNamespace(this, namespacePersonal,
                    namespacePersonalDelimiter);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    // RFC 9208 — GETQUOTA / GETQUOTAROOT completion
    private void dispatchQuotaComplete(ImapResponse response) {
        QuotaReplyHandler callback =
                (QuotaReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            callback.handleQuotaComplete();
        } else {
            callback.handleQuotaError(response.getMessage());
        }
    }

    private void dispatchAppendComplete(ImapResponse response) {
        AppendReplyHandler callback =
                (AppendReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            long uidValidity = 0;
            long uid = 0;
            String code = response.getResponseCode();
            if (code != null
                    && code.toUpperCase()
                            .startsWith("APPENDUID ")) {
                String[] parts = Tokens.split(code.substring(10));
                if (parts.length >= 2) {
                    try {
                        uidValidity = Long.parseLong(parts[0]);
                        uid = Long.parseLong(parts[1]);
                    } catch (NumberFormatException e) {
                        // ignore
                    }
                }
            }
            callback.handleAppendComplete(this, uidValidity, uid);
        } else {
            callback.handleFailed(this, response.getMessage());
        }
    }

    private void dispatchIdleComplete(ImapResponse response) {
        IdleEventHandler callback = idleEventHandler;
        currentCallback = null;
        idleEventHandler = null;
        state = restoreBaseState();

        if (callback != null) {
            callback.handleIdleComplete(this);
        }
    }

    private void dispatchCloseComplete(ImapResponse response) {
        CloseReplyHandler callback =
                (CloseReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.AUTHENTICATED;
        callback.handleClosed(this);
    }

    private void dispatchExpungeComplete(ImapResponse response) {
        ExpungeReplyHandler callback =
                (ExpungeReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.SELECTED;

        if (response.isOk()) {
            callback.handleExpungeComplete(this);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchSearchComplete(ImapResponse response) {
        SearchReplyHandler callback =
                (SearchReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.SELECTED;

        if (response.isOk()) {
            long[] results = new long[searchResults.size()];
            for (int i = 0; i < results.length; i++) {
                results[i] = searchResults.get(i);
            }
            searchResults.clear();
            callback.handleSearchResults(this, results);
        } else {
            searchResults.clear();
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchThreadComplete(ImapResponse response) {
        ThreadReplyHandler callback =
                (ThreadReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.SELECTED;

        if (response.isOk()) {
            callback.handleThread(this, pendingThreadData);
        } else {
            callback.handleError(this, response.getMessage());
        }
        pendingThreadData = "";
    }

    private void dispatchFetchComplete(ImapResponse response) {
        FetchReplyHandler callback =
                (FetchReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.SELECTED;

        if (response.isOk()) {
            callback.handleFetchComplete(this);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchStoreComplete(ImapResponse response) {
        StoreReplyHandler callback =
                (StoreReplyHandler) currentCallback;
        currentCallback = null;
        state = ImapState.SELECTED;

        if (response.isOk()) {
            callback.handleStoreComplete(this);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchCopyComplete(ImapResponse response) {
        CopyReplyHandler callback =
                (CopyReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();

        if (response.isOk()) {
            String code = response.getResponseCode();
            if (code != null
                    && code.toUpperCase()
                            .startsWith("COPYUID ")) {
                String[] parts = Tokens.split(code.substring(8));
                if (parts.length >= 3) {
                    try {
                        copyUidValidity = Long.parseLong(parts[0]);
                    } catch (NumberFormatException e) {
                        // ignore
                    }
                    copySourceUids = parts[1];
                    copyDestUids = parts[2];
                }
            }
            callback.handleCopyComplete(this, copyUidValidity,
                    copySourceUids, copyDestUids);
        } else {
            callback.handleError(this, response.getMessage());
        }
    }

    private void dispatchNoopComplete(ImapResponse response) {
        NoopReplyHandler callback =
                (NoopReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();
        callback.handleOk(this);
    }

    private void dispatchEnableComplete(ImapResponse response) {
        EnableReplyHandler callback =
                (EnableReplyHandler) currentCallback;
        currentCallback = null;
        ImapState base = restoreBaseState();
        state = base;
        if (response.isOk()) {
            for (String ext : pendingEnabled) {
                if ("UTF8=ACCEPT".equalsIgnoreCase(ext)) {
                    utf8AcceptEnabled = true;
                } else if ("NOTIFY".equalsIgnoreCase(ext)) {
                    notifyEnabled = true;
                }
            }
            callback.handleEnabled(this,
                    new ArrayList<String>(pendingEnabled));
        } else {
            callback.handleError(this, response.getMessage());
        }
        pendingEnabled.clear();
    }

    private void parseMetadataResponse(String rest) {
        int paren = rest.indexOf('(');
        if (paren < 0) {
            return;
        }
        pendingMetadataMailbox = unquote(rest.substring(0, paren).trim());
        String body = rest.substring(paren + 1, rest.lastIndexOf(')'));
        int i = 0;
        while (i < body.length()) {
            while (i < body.length() && body.charAt(i) == ' ') {
                i++;
            }
            if (i >= body.length()) {
                break;
            }
            int entryStart = i;
            if (body.charAt(i) == '/') {
                while (i < body.length() && body.charAt(i) != ' ') {
                    i++;
                }
            } else if (body.charAt(i) == '"') {
                i++;
                while (i < body.length()) {
                    if (body.charAt(i) == '\\') {
                        i += 2;
                    } else if (body.charAt(i) == '"') {
                        i++;
                        break;
                    } else {
                        i++;
                    }
                }
            }
            String entry = body.substring(entryStart, i).trim();
            if (entry.startsWith("\"")) {
                entry = unquote(entry);
            }
            while (i < body.length() && body.charAt(i) == ' ') {
                i++;
            }
            if (i >= body.length()) {
                break;
            }
            String value;
            if (body.charAt(i) == '"') {
                int valStart = i;
                i++;
                while (i < body.length()) {
                    if (body.charAt(i) == '\\') {
                        i += 2;
                    } else if (body.charAt(i) == '"') {
                        i++;
                        break;
                    } else {
                        i++;
                    }
                }
                value = unquote(body.substring(valStart, i));
            } else {
                int valStart = i;
                while (i < body.length() && body.charAt(i) != ' ') {
                    i++;
                }
                value = body.substring(valStart, i);
            }
            pendingMetadataEntries.put(entry, value);
        }
    }

    private void dispatchGetMetadataComplete(ImapResponse response) {
        MetadataReplyHandler callback =
                (MetadataReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();
        if (response.isOk()) {
            callback.handleGetMetadata(this, pendingMetadataMailbox,
                    new LinkedHashMap<String, String>(pendingMetadataEntries));
        } else {
            callback.handleMetadataError(this, response.getMessage());
        }
        pendingMetadataEntries.clear();
    }

    private void dispatchSetMetadataComplete(ImapResponse response) {
        MetadataReplyHandler callback =
                (MetadataReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();
        if (response.isOk()) {
            callback.handleSetMetadata(this);
        } else {
            callback.handleMetadataError(this, response.getMessage());
        }
    }

    private void dispatchNotifyComplete(ImapResponse response) {
        NotifyReplyHandler callback =
                (NotifyReplyHandler) currentCallback;
        currentCallback = null;
        state = restoreBaseState();
        if (response.isOk()) {
            callback.handleNotifyComplete(this);
        } else {
            callback.handleNotifyError(this, response.getMessage());
        }
    }

    private void dispatchCompressComplete(ImapResponse response) {
        CompressReplyHandler callback =
                (CompressReplyHandler) currentCallback;
        currentCallback = null;
        ImapState base = restoreBaseState();
        if (response.isOk()) {
            deflateLayer = new ImapDeflateLayer();
            stripCompressCapability();
            state = base;
            callback.handleOk(this);
        } else {
            state = base;
            callback.handleError(this, response.getMessage());
        }
    }

    // ── Helpers ──

    private void sendWireBytes(byte[] plaintext) {
        if (deflateLayer != null) {
            plaintext = deflateLayer.compressAndFlush(plaintext);
        }
        endpoint.send(ByteBuffer.wrap(plaintext));
    }

    private java.nio.charset.Charset wireCharset() {
        return utf8AcceptEnabled
                ? StandardCharsets.UTF_8
                : StandardCharsets.US_ASCII;
    }

    private void sendWireBuffer(ByteBuffer plaintext) {
        if (deflateLayer != null) {
            byte[] in = new byte[plaintext.remaining()];
            plaintext.get(in);
            sendWireBytes(in);
        } else {
            endpoint.send(plaintext);
        }
    }

    private void stripCompressCapability() {
        for (int i = capabilities.size() - 1; i >= 0; i--) {
            if ("COMPRESS=DEFLATE".equalsIgnoreCase(
                    capabilities.get(i))) {
                capabilities.remove(i);
            }
        }
    }

    private ImapState restoreBaseState() {
        return wasSelected ? ImapState.SELECTED
                : ImapState.AUTHENTICATED;
    }

    private void fireServiceClosing(String message) {
        if (currentCallback instanceof ReplyHandler) {
            ((ReplyHandler) currentCallback).handleServiceClosing(message);
        }
    }

    private void parseCapabilities(String data) {
        capabilities.clear();
        String[] tokens = Tokens.split(data);
        for (String token : tokens) {
            if (capabilities.size() >= MAX_CAPABILITIES) {
                failServer("Too many capabilities from server");
                return;
            }
            capabilities.add(token);
        }
    }

    private void resetCopyData() {
        copyUidValidity = 0;
        copySourceUids = null;
        copyDestUids = null;
    }

    static String quoteString(String value) {
        if (value == null) {
            return "\"\"";
        }
        boolean needsEscape = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\' || c < 0x20 || c == 0x7f) {
                needsEscape = true;
                break;
            }
        }
        if (needsEscape) {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    continue;
                }
                if (c == '"' || c == '\\') {
                    sb.append('\\');
                }
                sb.append(c);
            }
            sb.append('"');
            return sb.toString();
        }
        return "\"" + value + "\"";
    }

    private static String unquote(String value) {
        if (value == null) {
            return "";
        }
        if (value.startsWith("\"") && value.endsWith("\"")
                && value.length() >= 2) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    static String[] parseFlags(String flagsData) {
        String data = flagsData.trim();
        if (data.startsWith("(") && data.endsWith(")")) {
            data = data.substring(1, data.length() - 1).trim();
        }
        return Tokens.split(data);
    }

    private static String extractToken(String data, int start) {
        int end = start;
        while (end < data.length()
                && data.charAt(end) != ' '
                && data.charAt(end) != ')'
                && data.charAt(end) != ']') {
            end++;
        }
        return data.substring(start, end);
    }

    private static String[] extractQuotedFields(String data,
                                                 int start,
                                                 int maxFields) {
        List<String> fields = new ArrayList<String>();
        int pos = start;
        while (pos < data.length() && fields.size() < maxFields) {
            while (pos < data.length() && data.charAt(pos) == ' ') {
                pos++;
            }
            if (pos >= data.length() || data.charAt(pos) == ')') {
                break;
            }
            if (data.charAt(pos) == '"') {
                int end = data.indexOf('"', pos + 1);
                if (end < 0) {
                    break;
                }
                fields.add(data.substring(pos + 1, end));
                pos = end + 1;
            } else if (data.charAt(pos) == '(') {
                int depth = 1;
                int end = pos + 1;
                while (end < data.length() && depth > 0) {
                    if (data.charAt(end) == '(') {
                        depth++;
                    } else if (data.charAt(end) == ')') {
                        depth--;
                    }
                    end++;
                }
                fields.add(data.substring(pos, end));
                pos = end;
            } else {
                int end = pos;
                while (end < data.length()
                        && data.charAt(end) != ' '
                        && data.charAt(end) != ')') {
                    end++;
                }
                fields.add(data.substring(pos, end));
                pos = end;
            }
        }
        return fields.toArray(new String[0]);
    }

    /**
     * Task to resume reading after a FETCH literal handler signals
     * readiness for more data.
     */
    private class FetchResumeTask implements Runnable {
        @Override
        public void run() {
            // the handler may call from any thread
            endpoint.execute(new Runnable() {
                @Override
                public void run() {
                    fetchPaused = false;
                    if (compressed != null) {
                        scheduleInflate();
                    } else {
                        endpoint.resumeRead();
                    }
                }
            });
        }
    }
}
