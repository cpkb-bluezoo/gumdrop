/*
 * ImapProtocolHandler.java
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

package org.bluezoo.gumdrop.imap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.SecureRandom;
import java.text.MessageFormat;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.SignStyle;
import java.time.format.TextStyle;
import java.time.temporal.ChronoField;
import java.text.ParseException;
import java.util.Collections;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.DataFormatException;

import org.bluezoo.gumdrop.mailbox.MailboxChange;
import org.bluezoo.gumdrop.mailbox.MailboxInUseException;
import org.bluezoo.gumdrop.mailbox.MailboxListener;
import org.bluezoo.gumdrop.ByteStreamLexer;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.StorageExecutor;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.TokenErrorRecovery;
import org.bluezoo.gumdrop.util.Tokens;
import org.bluezoo.util.ByteArrays;
import org.bluezoo.gumdrop.auth.GssapiServer;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.util.JulWarnings;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.auth.SaslUtils;
import org.bluezoo.gumdrop.mime.HeaderLineTooLongException;
import org.bluezoo.gumdrop.mime.HeaderValueTooLongException;
import org.bluezoo.gumdrop.imap.server.AppendCompleteState;
import org.bluezoo.gumdrop.imap.server.AppendDataHandler;
import org.bluezoo.gumdrop.imap.server.AppendState;
import org.bluezoo.gumdrop.imap.server.AuthenticatedHandler;
import org.bluezoo.gumdrop.imap.server.AuthenticatedStatusState;
import org.bluezoo.gumdrop.imap.server.AuthenticateState;
import org.bluezoo.gumdrop.imap.server.ClientConnected;
import org.bluezoo.gumdrop.imap.server.CloseState;
import org.bluezoo.gumdrop.imap.server.ConnectedState;
import org.bluezoo.gumdrop.imap.server.CopyState;
import org.bluezoo.gumdrop.imap.server.CreateState;
import org.bluezoo.gumdrop.imap.server.DeleteState;
import org.bluezoo.gumdrop.imap.server.ExpungeState;
import org.bluezoo.gumdrop.imap.server.FetchState;
import org.bluezoo.gumdrop.imap.server.ListState;
import org.bluezoo.gumdrop.imap.server.MoveState;
import org.bluezoo.gumdrop.imap.server.NotAuthenticatedHandler;
import org.bluezoo.gumdrop.imap.server.QuotaState;
import org.bluezoo.gumdrop.imap.server.RenameState;
import org.bluezoo.gumdrop.imap.server.SearchState;
import org.bluezoo.gumdrop.imap.server.SelectedHandler;
import org.bluezoo.gumdrop.imap.server.SelectedStatusState;
import org.bluezoo.gumdrop.imap.server.SelectState;
import org.bluezoo.gumdrop.imap.server.StoreState;
import org.bluezoo.gumdrop.imap.server.SubscribeState;
import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.ImapMessageDescriptor;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxAttribute;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxStore;
import org.bluezoo.gumdrop.mailbox.MessageDescriptor;
import org.bluezoo.gumdrop.mailbox.MessageSet;
import org.bluezoo.gumdrop.mailbox.SearchCriteria;
import org.bluezoo.gumdrop.mailbox.StoreAction;
import org.bluezoo.gumdrop.quota.Quota;
import org.bluezoo.gumdrop.quota.QuotaManager;
import org.bluezoo.gumdrop.quota.QuotaPolicy;
import org.bluezoo.gumdrop.util.ByteBufferPool;
import org.bluezoo.gumdrop.telemetry.Span;
import org.bluezoo.gumdrop.telemetry.SpanKind;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * IMAP4rev2 server protocol handler (RFC 9051).
 *
 * <p>Implements the IMAP protocol with the transport layer fully decoupled:
 * <ul>
 * <li>Transport operations delegate to an {@link Endpoint} reference
 *     received in {@link #connected(Endpoint)}</li>
 * <li>Line parsing uses a streaming {@link ImapServerLexer} (issue #85):
 *     bytes are tokenised as they arrive rather than buffered into whole
 *     lines - see {@link ByteStreamLexer}. IMAP literals ({@code {nnn}})
 *     use {@link ByteStreamLexer#enterRaw(long)}, triggered by inspecting
 *     accumulated text when a {@code CRLF} token arrives (literals only
 *     ever appear immediately before one) - general-purpose literals are
 *     buffered and spliced back into the reassembled command text exactly
 *     as before; APPEND's own message-body literal is untouched and still
 *     streams straight to mailbox storage</li>
 * <li>TLS upgrade uses {@link Endpoint#startTLS()}</li>
 * <li>Security info uses {@link Endpoint#getSecurityInfo()}</li>
 * </ul>
 *
 * <p>IMAP Protocol States (RFC 9051 section 3):
 * <ul>
 *   <li>NOT_AUTHENTICATED - initial state, authentication required</li>
 *   <li>AUTHENTICATED - logged in, can list/select mailboxes</li>
 *   <li>SELECTED - mailbox selected, can access messages</li>
 *   <li>LOGOUT - connection closing</li>
 * </ul>
 *
 * <p>Supported extensions:
 * <ul>
 *   <li>IDLE - RFC 2177 (push notifications)</li>
 *   <li>NAMESPACE - RFC 2342</li>
 *   <li>MOVE - RFC 6851</li>
 *   <li>QUOTA - RFC 9208</li>
 *   <li>SASL - RFC 4422, RFC 4959 (initial response), mechanisms:
 *       PLAIN (RFC 4616), LOGIN, SCRAM (RFC 5802),
 *       OAUTHBEARER (RFC 7628), EXTERNAL (RFC 4422 Appendix A)</li>
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see ProtocolHandler
 * @see ImapServerLexer
 * @see ImapListener
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9051">RFC 9051 - IMAP4rev2</a>
 */
public final class ImapProtocolHandler
        implements ProtocolHandler, ByteStreamLexer.Handler<ImapServerLexer.Token> {

    private static final Logger LOGGER =
            Logger.getLogger(ImapProtocolHandler.class.getName());

    private EventLogger events() {
        // before the handler is connected, events go to a configuration of its own
        TelemetryConfig telemetry = endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(ImapProtocolHandler.class, L10N);
    }
    static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.imap.L10N");

    static final Charset US_ASCII = StandardCharsets.US_ASCII;
    static final Charset UTF_8 = StandardCharsets.UTF_8;
    private final CharsetDecoder asciiDecoder = US_ASCII.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    private final CharsetDecoder utf8Decoder = UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);

    private static final String CRLF = "\r\n";
    private static final SecureRandom RANDOM = new SecureRandom();

    enum ImapState {
        NOT_AUTHENTICATED,
        AUTHENTICATED,
        SELECTED,
        LOGOUT
    }

    enum AuthState {
        NONE,
        PLAIN_RESPONSE,
        LOGIN_USERNAME,
        LOGIN_PASSWORD,
        SCRAM_INITIAL,
        SCRAM_FINAL,
        OAUTH_RESPONSE,
        GSSAPI_EXCHANGE
    }

    // Transport reference (set in connected())
    private Endpoint endpoint;

    private final ImapListener server;

    // Handler instances
    private ClientConnected clientConnected;
    private NotAuthenticatedHandler notAuthenticatedHandler;
    private AuthenticatedHandler authenticatedHandler;
    private SelectedHandler selectedHandler;
    private AppendDataHandler appendDataHandler;

    private Realm realm;

    // Session state
    private ImapState state = ImapState.NOT_AUTHENTICATED;
    private String authenticatedUser = null;

    // Mailbox state
    private MailboxStore store = null;
    private volatile Mailbox selectedMailbox = null;
    private boolean selectedReadOnly = false;
    private int lastReportedExists = -1;
    private Mailbox uidIndexMailbox = null;
    private int uidIndexMessageCount = -1;
    private long uidIndexUidNext = -1;
    private UidSequenceIndex uidSequenceIndex = null;

    // Command parsing
    private String currentTag = null;

    // Streaming lexer (issue #85) and per-segment/per-command parse state.
    // "Segment" = one physical KEYWORD/SP/TEXT/CRLF span (what LineParser
    // used to hand to lineReceived() as one buffered line); a "command"
    // can span several segments when literals are involved, exactly as
    // pendingCommand used to accumulate across them.
    private final ImapServerLexer lexer;
    private final TokenErrorRecovery<ImapServerLexer.Token> lexerRecovery =
            new TokenErrorRecovery<ImapServerLexer.Token>(ImapServerLexer.Token.CRLF);
    private boolean freshCommand = true;
    private String pendingTagText = "";
    private boolean pendingHasSp;
    private final StringBuilder argsBuilder = new StringBuilder();
    private int segmentByteCount;
    private String segmentError;
    private boolean inGeneralLiteralContinuation;

    // SASL authentication
    private AuthState authState = AuthState.NONE;
    private String pendingAuthTag = null;
    private String pendingAuthUsername = null;
    private String authChallenge = null;
    private String authNonce = null;
    private String scramStoredKey = null;
    private String scramServerKey = null;
    private int scramIterations = 4096;
    private GssapiServer.GssapiExchange gssapiExchange = null;

    // IDLE state
    private boolean idling = false;

    /** The most changes held for a client that has not yet been told. */
    private static final int MAX_PENDING_CHANGES = 10000;

    /** Changes others made that the selected mailbox's view does not have yet. */
    private final List<MailboxChange> pendingChanges = new ArrayList<MailboxChange>();

    /** Hears of changes on whatever thread made them; brings them to the loop. */
    private final MailboxListener changeListener = new MailboxListener() {
        @Override
        public void mailboxChanged(final MailboxChange change) {
            Endpoint connection = endpoint;
            if (connection != null) {
                connection.execute(new Runnable() {
                    @Override
                    public void run() {
                        changed(change);
                    }
                });
            }
        }
    };
    private String idleTag = null;

    /**
     * Timeout for the CountDownLatch await in {@link #finishAsyncWriter},
     * run on the shared StorageExecutor pool (see {@link #submitStorage}).
     * finish() does genuine blocking file I/O on whatever thread calls it,
     * so blocking a pool thread here is by design; the timeout is a safety
     * net against a completion handler that never fires (a stuck or
     * silently-dropped I/O callback), since the pool is small and shared
     * across every protocol's blocking work - a handful of stuck APPENDs
     * could otherwise exhaust it entirely.
     */
    private static final long STORAGE_WRITE_TIMEOUT_SECONDS = 30L;

    // Mailbox update tracking for EXPUNGE detection
    private List<String> lastReportedUIDs;

    // STARTTLS state
    private boolean starttlsUsed = false;

    // CONDSTORE/QRESYNC per-connection state
    private boolean condstoreEnabled = false;
    private boolean qresyncEnabled = false;

    // RFC 4978 - COMPRESS=DEFLATE wire encoding (null until negotiated)
    private ImapDeflateLayer deflateLayer;

    /**
     * Feeds decompressed bytes to the lexer as the deflate layer produces
     * them, and stops the stream once the connection has closed.
     */
    private final ImapDeflateLayer.Sink inflatedSink = new ImapDeflateLayer.Sink() {
        @Override
        public boolean inflated(ByteBuffer plaintext) {
            int before = plaintext.remaining();
            feed(plaintext);
            inflatedThisTurn += before - plaintext.remaining();
            if (!endpoint.isOpen()) {
                return false;
            }
            // Leave the rest compressed while it cannot be acted on, and
            // let other connections have the loop between turns
            inflateStopped = holds > 0 || appendPaused
                    || inflatedThisTurn >= INFLATE_PER_TURN;
            return !inflateStopped;
        }
    };

    // RFC 6855 - UTF8=ACCEPT (UTF-8 on the wire after ENABLE)
    private boolean utf8AcceptEnabled;

    // RFC 5465 - NOTIFY (selective push)
    private boolean notifyEnabled;
    private String selectedMailboxName;
    private final ImapNotifySupport notifySupport;
    private final ImapMetadataSupport metadataSupport;
    private ImapMetadataFileStore metadataFileStore;

    // APPEND literal state
    private String appendTag = null;
    private Mailbox appendMailbox = null;
    /**
     * The mailbox an APPEND of this handler opened itself, and so must close.
     * Distinct from {@link #appendMailbox}, which an application's own
     * append handler may also supply and own.
     */
    private Mailbox appendOpened = null;
    /** True once {@link #disconnected()} has run; late completions check it. */
    private boolean disconnected;
    /**
     * How many commands (realm or storage work) are being waited on. While
     * any is, input is held back rather than run, so that a command sent
     * behind another cannot overtake it or see its state half made.
     */
    private int holds;
    /**
     * Input held back while a command was in flight, or the incomplete token
     * it ended with, in read mode. Run before anything newer.
     */
    private ByteBuffer retained;

    /** How much plaintext is taken from a compressed stream in one turn. */
    private static final int INFLATE_PER_TURN = 65536;

    // compressed input not yet inflated, or null if there is none to come
    private ByteBuffer compressed;
    private int inflatedThisTurn;
    private boolean inflateStopped;
    private TimerHandle inflateTimer;
    // an APPEND is waiting for the mailbox to take what it has been given
    private boolean appendPaused;
    /** Set when STARTTLS has begun: whatever followed it in the clear is dropped. */
    private boolean dropInput;
    /** Failed logins made on this connection. */
    private int failedAuthAttempts;
    private long appendLiteralRemaining = 0;
    private String appendMailboxName = null;
    private long appendMessageSize = 0;

    // APPEND async-open buffering: opening the target mailbox is blocking disk
    // I/O (file lock + index scan), so it is offloaded. While it is in flight
    // {@code appendMailboxOpening} is true and literal bytes read off the wire
    // are buffered in {@code appendPendingData}, then flushed once the mailbox
    // is ready. If the open fails, {@code appendDiscarding} drains the client's
    // remaining literal so the protocol stays in sync before the NO is sent.
    private boolean appendMailboxOpening = false;
    private boolean appendDiscarding = false;
    private ByteArrayOutputStream appendPendingData = null;
    /** Maildir async append writer; writes are AFC, finish/move is offloaded. */
    private AsyncMessageWriter appendWriter = null;
    private Set<Flag> appendFlags = null;
    private OffsetDateTime appendInternalDate = null;

    // General-purpose command literal state (RFC 7888 LITERAL-): raw bytes
    // accumulate here while a non-APPEND literal is being read via
    // lexer.enterLiteral() (see rawBytes()); once complete, decoded as
    // UTF-8 and spliced back into argsBuilder, exactly as the
    // pre-conversion pendingCommand/commandLiteralBuffer splicing did.
    private long generalLiteralRemaining = 0;
    /** The most literal data a command may carry before the client logs in. */
    private static final long MAX_PRE_AUTH_LITERAL_BYTES = 8192;
    /** What the literals of the command being read add up to so far. */
    private long commandLiteralBytes;
    private ByteArrayOutputStream generalLiteralBuffer;

    // Telemetry
    private Span sessionSpan;
    private Span authenticatedSpan;

    /**
     * Creates a new IMAP endpoint handler.
     *
     * @param server the IMAP server configuration
     */
    public ImapProtocolHandler(ImapListener server) {
        this.server = server;
        ByteStreamLexer.checkTokenCap(server.getMaxLineLength(), server.getMaxNetInSize());
        this.lexer = new ImapServerLexer(this, server.getMaxLineLength());
        this.notifySupport = new ImapNotifySupport(new ImapNotifyHandlerHost(this));
        this.metadataSupport = new ImapMetadataSupport(
                new ImapMetadataHandlerHost(this));
    }

    // -- ProtocolHandler implementation --

    @Override
    public void connected(Endpoint endpoint) {
        this.endpoint = endpoint;

        // until the client has logged in it has the login timeout, not the
        // (longer) one that a logged-in session gets
        endpoint.setIdleTimeout(server.getLoginTimeoutMs(), null);

        initConnectionTrace();
        startSessionSpan();

        if (endpoint.isSecure()) {
            return;
        }

        try {
            sendGreeting();
        } catch (IOException e) {
            events().warn("warn.error_sending_greeting").thrown(e).emit();
            endpoint.close();
        }
    }

    @Override
    public void receive(ByteBuffer buffer) {
        if (deflateLayer == null) {
            feed(buffer);
            deliverWaiting();
            return;
        }
        ByteBuffer input = buffer;
        if (compressed != null) {
            // reading is paused while input waits, but what had already
            // been read may still arrive
            input = ByteBuffer.allocate(compressed.remaining() + buffer.remaining());
            input.put(compressed).put(buffer).flip();
        }
        inflate(input, input != buffer);
        buffer.position(buffer.limit());
    }

    /**
     * Inflates until the input is used up, a command has to be waited for,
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
            deflateLayer.inflate(input, inflatedSink);
        } catch (DataFormatException e) {
            events().warn("warn.compress_inflate_failed").thrown(e).emit();
            compressed = null;
            endpoint.close();
            return;
        }
        if (inflateStopped && endpoint.isOpen()) {
            if (owned) {
                compressed = input;
            } else {
                ByteBuffer rest = ByteBuffer.allocate(input.remaining());
                rest.put(input).flip();
                compressed = rest;
            }
            endpoint.pauseRead();
            if (holds == 0 && !appendPaused) {
                scheduleInflate();
            }
        } else {
            compressed = null;
            if (waiting && holds == 0 && !appendPaused) {
                endpoint.resumeRead();
            }
        }
        deliverWaiting();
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
                if (compressed != null && deflateLayer != null && endpoint.isOpen()
                        && holds == 0 && !appendPaused) {
                    inflate(compressed, true);
                }
            }
        });
    }

    /**
     * Feeds plaintext (as read, or as decompressed) to the lexer, holding
     * back what follows a command whose answer has not come yet.
     *
     * <p>Whatever the lexer leaves unconsumed at the end is the caller's to
     * keep, as for {@link org.bluezoo.gumdrop.ByteStreamLexer#feed}, unless
     * input is held, in which case it is taken over here.
     */
    private void feed(ByteBuffer plain) {
        if (retained != null) {
            // Held input, and any incomplete token it ended with, comes first
            ByteBuffer merged = ByteBuffer.allocate(
                    retained.remaining() + plain.remaining());
            merged.put(retained);
            merged.put(plain);
            merged.flip();
            retained = null;
            feedOwned(merged);
            return;
        }
        if (holds > 0) {
            retain(plain);
            return;
        }
        lex(plain);
        if (dropInput) {
            dropInput = false;
            plain.position(plain.limit());
        } else if (holds > 0 && plain.hasRemaining()) {
            retain(plain);
        }
    }

    /** As {@link #feed}, for a buffer that nobody else will keep the rest of. */
    private void feedOwned(ByteBuffer buf) {
        if (holds > 0 || !endpoint.isOpen()) {
            retained = endpoint.isOpen() ? buf : null;
            return;
        }
        lex(buf);
        if (dropInput) {
            dropInput = false;
            return;
        }
        if (buf.hasRemaining() && endpoint.isOpen()) {
            retained = buf;
        }
    }

    /**
     * Feeds the lexer for as long as it makes progress. It stops each time
     * it gives up on a line that is too long, leaving the rest of the line
     * for the next read, so a long line would otherwise be worked off one
     * small piece per read.
     */
    private void lex(ByteBuffer buf) {
        int before;
        do {
            before = buf.remaining();
            lexer.feed(buf);
        } while (buf.hasRemaining() && buf.remaining() < before
                && holds == 0 && !dropInput && endpoint.isOpen());
    }

    /** Takes what is left of {@code plain} into {@link #retained}. */
    private void retain(ByteBuffer plain) {
        if (!plain.hasRemaining()) {
            return;
        }
        ByteBuffer copy = ByteBuffer.allocate(plain.remaining());
        copy.put(plain);
        copy.flip();
        retained = copy;
    }

    /** How much input is being kept until it can be acted on. */
    int heldBytes() {
        return (retained == null ? 0 : retained.capacity())
                + (compressed == null ? 0 : compressed.capacity());
    }

    /** Starts waiting for a command: input is held until {@link #endHold()}. */
    private void beginHold() {
        if (holds++ == 0) {
            endpoint.pauseRead();
        }
    }

    /**
     * Ends the wait begun by {@link #beginHold()} and, once no command is
     * left in flight, runs the input held in the meantime.
     */
    private void endHold() {
        if (--holds > 0) {
            return;
        }
        holds = 0;
        if (compressed == null) {
            endpoint.resumeRead();
        }
        while (holds == 0 && retained != null && endpoint.isOpen()) {
            ByteBuffer held = retained;
            retained = null;
            int before = held.remaining();
            feedOwned(held);
            if (retained != null && retained.remaining() == before) {
                // nothing more can be made of it until more arrives
                break;
            }
        }
        if (holds == 0) {
            deliverWaiting();
            if (compressed != null) {
                scheduleInflate();
            }
        }
    }

    @Override
    public void disconnected() {
        compressed = null;
        if (inflateTimer != null) {
            inflateTimer.cancel();
            inflateTimer = null;
        }
        disconnected = true;
        retained = null;
        try {
            if (clientConnected != null) {
                clientConnected.disconnected();
            }

            if (state != ImapState.LOGOUT) {
                endSessionSpanError("Client disconnected");
            } else {
                endSessionSpan("Connection closed");
            }
        } finally {
            notifySupport.disconnected();
            offloadCloseMailboxAndStore();
            if (deflateLayer != null) {
                deflateLayer.close();
                deflateLayer = null;
            }
        }
    }

    /**
     * True if the name is the mailbox this session has selected. That mailbox
     * is already open and held by this session, so it is used as it is: an
     * mbox mailbox cannot be opened a second time, and the second open would
     * wait for the first to be closed, holding a storage thread until it
     * gave up.
     */
    private boolean isSelectedMailbox(String name) {
        if (selectedMailbox == null || name == null
                || selectedMailboxName == null) {
            return false;
        }
        return name.equals(selectedMailboxName)
                || ("INBOX".equalsIgnoreCase(name)
                        && "INBOX".equalsIgnoreCase(selectedMailboxName));
    }

    /**
     * Closes a mailbox opened for an APPEND, unless it is the session's
     * selected mailbox, which the APPEND only borrowed.
     */
    private void closeAppendTarget(Mailbox mb) throws IOException {
        if (mb != selectedMailbox) {
            mb.close(false);
        }
    }

    /**
     * Best-effort offload of mailbox/store close so disconnect never blocks
     * the SelectorLoop on lock release or sidecar flushes.
     */
    private void offloadCloseMailboxAndStore() {
        final Mailbox mb = selectedMailbox;
        final MailboxStore st = store;
        // An APPEND to the selected mailbox borrowed it: close it once
        final Mailbox am = (appendOpened == selectedMailbox) ? null : appendOpened;
        final AsyncMessageWriter aw = appendWriter;
        selectedMailbox = null;
        selectedMailboxName = null;
        store = null;
        metadataFileStore = null;
        appendOpened = null;
        appendWriter = null;
        appendMailbox = null;
        if (mb == null && st == null && am == null && aw == null) {
            return;
        }
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() {
                abandon(aw, am);
                if (mb != null) {
                    try {
                        mb.close(false);
                    } catch (IOException e) {
                        events().warn("warn.error_closing_mailbox_on_disconnect").thrown(e).emit();
                    }
                }
                if (st != null) {
                    try {
                        st.close();
                    } catch (IOException e) {
                        events().warn("warn.error_closing_store_on_disconnect").thrown(e).emit();
                    }
                }
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void result) {
                // Best-effort; connection is already gone
            }

            @Override
            public void failed(Throwable error) {
                LOGGER.log(Level.FINE,
                        L10N.getString("debug.disconnect_close_offload_failed"), error);
            }
        }, false);
    }

    /**
     * Aborts an append writer and closes the mailbox it was writing to,
     * logging and swallowing any failure. Blocking: run on a storage thread.
     */
    private void abandon(AsyncMessageWriter writer, Mailbox mailbox) {
        if (writer != null) {
            try {
                writer.abort();
            } catch (Exception e) {
                LOGGER.log(Level.FINE, L10N.getString("debug.error_aborting_append_writer"), e);
            }
        }
        if (mailbox != null && mailbox != selectedMailbox) {
            try {
                mailbox.close(false);
            } catch (IOException e) {
                events().warn("warn.error_closing_abandoned_mailbox").thrown(e).emit();
            }
        }
    }

    /**
     * Closes, off the loop, a mailbox or store that nothing refers to any
     * longer: one that finished opening after the client had gone, or that
     * another command has since replaced. Safe to call after disconnect.
     */
    private void closeOffLoop(final Mailbox mailbox, final boolean expunge,
            final MailboxStore mailStore) {
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() {
                if (mailbox != null) {
                    try {
                        mailbox.close(expunge);
                    } catch (IOException e) {
                        events().warn("warn.error_closing_abandoned_mailbox").thrown(e).emit();
                    }
                }
                if (mailStore != null) {
                    try {
                        mailStore.close();
                    } catch (IOException e) {
                        events().warn("warn.error_closing_abandoned_store").thrown(e).emit();
                    }
                }
                return null;
            }
        }, ignoringResult(), false);
    }

    /** A storage callback that has nothing to do with the outcome. */
    private StorageExecutor.Callback<Void> ignoringResult() {
        return new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void result) {
                // Best-effort
            }

            @Override
            public void failed(Throwable error) {
                LOGGER.log(Level.FINE,
                        L10N.getString("debug.disconnect_close_offload_failed"), error);
            }
        };
    }

    @Override
    public void securityEstablished(SecurityInfo info) {
        if (state == ImapState.NOT_AUTHENTICATED && !starttlsUsed) {
            try {
                sendGreeting();
            } catch (IOException e) {
                events().warn("warn.failed_send_greeting_after_tls").thrown(e).emit();
                closeEndpoint();
            }
        }
    }

    @Override
    public void error(Exception cause) {
        JulWarnings.transportError(LOGGER, L10N.getString("warn.imap_transport_error"), cause);
        closeEndpoint();
    }

    // -- ByteStreamLexer.Handler implementation (issue #85) --

    // RFC 9051 section 2.2: KEYWORD [SP TEXT] CRLF, the same outer shape
    // as every other server lexer in this conversion. TEXT is delivered in
    // zero-copy chunks (see ImapServerLexer / ByteStreamLexer); this
    // dispatcher accumulates a "tag" and an "args-so-far" text, exactly
    // mirroring the old whole-line decode's tag/rest split, and enforces
    // the combined per-segment length budget itself (matching the
    // pre-conversion "lineLength > maxLineLength + 2" whole-line check),
    // since free-form text is intentionally exempt from the lexer's own
    // cap.
    //
    // Whether a KEYWORD/SP pair is genuinely a fresh command's tag, or
    // just leftover text after resuming from a literal's raw bytes (which
    // may not have been preceded by a space - e.g. a literal immediately
    // followed by ")" closing a list), is tracked by {@code freshCommand}:
    // once false, KEYWORD/SP content is appended into argsBuilder
    // verbatim instead of being captured as the tag.
    @Override
    public boolean token(ImapServerLexer.Token type, ByteBuffer window) {
        if (lexerRecovery.handleToken(type)) {
            // Discarding the remainder of a segment already rejected by
            // tokenTooLong(); the error reply was already sent there.
            return false;
        }
        switch (type) {
            case KEYWORD:
                segmentByteCount = window.remaining();
                if (segmentError == null) {
                    try {
                        String text = decodeCommandText(window);
                        if (freshCommand) {
                            pendingTagText = text;
                        } else {
                            argsBuilder.append(text);
                        }
                    } catch (CharacterCodingException e) {
                        segmentError = L10N.getString(
                                "imap.err.invalid_command_encoding");
                    }
                }
                return false;
            case SP:
                segmentByteCount += 1;
                if (segmentError == null) {
                    if (freshCommand) {
                        freshCommand = false;
                        pendingHasSp = true;
                    } else {
                        argsBuilder.append(' ');
                    }
                }
                return true; // latch text mode for the rest of the segment
            case TEXT:
                if (segmentError == null) {
                    int len = window.remaining();
                    if (segmentByteCount + len > server.getMaxLineLength()) {
                        segmentError = L10N.getString("imap.err.line_too_long");
                    } else {
                        try {
                            argsBuilder.append(decodeCommandText(window));
                            segmentByteCount += len;
                        } catch (CharacterCodingException e) {
                            segmentError = L10N.getString(
                                    "imap.err.invalid_command_encoding");
                        }
                    }
                }
                return false;
            case CRLF:
                dispatchLine();
                return false;
            default:
                return false;
        }
    }

    @Override
    public void rawBytes(ByteBuffer slice) {
        // Discriminator matches the pre-conversion receive()'s own check
        // order: an APPEND literal in progress always takes priority.
        if (appendLiteralRemaining > 0) {
            handleAppendLiteralBytes(slice);
        } else {
            handleGeneralLiteralBytes(slice);
        }
    }

    @Override
    public void tokenTooLong() {
        boolean alreadyDiscarding = lexerRecovery.isDiscarding();
        lexerRecovery.beginDiscard();
        if (alreadyDiscarding) {
            // the same over-long line, still being worked through
            return;
        }
        String tag = tagForBadLine();
        // A segment this malformed makes the whole in-progress command
        // (including any literal-continuation state) unreliable; abandon
        // it entirely rather than trying to resume mid-command. The
        // pre-conversion code did not reset pendingCommand on
        // lineTooLong() for a continuation segment specifically, which
        // looks like a latent bug (a subsequent line would be wrongly
        // treated as continuing the abandoned command) - resetting fully
        // here is a deliberate, safer deviation, not a faithfulness gap.
        resetCommandState();
        try {
            sendTaggedBad(tag, L10N.getString("imap.err.line_too_long"));
        } catch (IOException e) {
            events().warn("warn.error_sending_line_too_long_reply").thrown(e).emit();
        }
    }

    private String decodeAscii(ByteBuffer window) throws CharacterCodingException {
        return asciiDecoder.decode(window).toString();
    }

    private static boolean containsNonAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7f) {
                return true;
            }
        }
        return false;
    }

    private String decodeCommandText(ByteBuffer window)
            throws CharacterCodingException {
        ByteBuffer dup = window.duplicate();
        if (utf8AcceptEnabled) {
            try {
                return utf8Decoder.decode(dup).toString();
            } finally {
                utf8Decoder.reset();
            }
        }
        try {
            return asciiDecoder.decode(dup).toString();
        } finally {
            asciiDecoder.reset();
        }
    }

    /**
     * Returns whether RFC 6855 UTF8=ACCEPT is active on this connection.
     *
     * @return true after successful {@code ENABLE UTF8=ACCEPT}
     */
    public boolean isUtf8AcceptEnabled() {
        return utf8AcceptEnabled;
    }

    /**
     * Returns whether RFC 5465 NOTIFY is active on this connection.
     *
     * @return true after successful {@code ENABLE NOTIFY}
     */
    public boolean isNotifyEnabled() {
        return notifyEnabled;
    }

    boolean isCondstoreEnabled() {
        return condstoreEnabled;
    }

    boolean isQresyncEnabled() {
        return qresyncEnabled;
    }

    boolean isSelectedState() {
        return state == ImapState.SELECTED;
    }

    void notifySendUntagged(String line) throws IOException {
        sendUntagged(line);
    }

    void notifySendTaggedOk(String tag, String message) throws IOException {
        sendTaggedOk(tag, message);
    }

    void notifySendTaggedNo(String tag, String message) throws IOException {
        sendTaggedNo(tag, message);
    }

    void notifySendTaggedBad(String tag, String message) throws IOException {
        sendTaggedBad(tag, message);
    }

    ImapListener getServer() {
        return server;
    }

    MailboxStore getMailboxStore() {
        return store;
    }

    Mailbox getSelectedMailbox() {
        return selectedMailbox;
    }

    String getSelectedMailboxName() {
        return selectedMailboxName;
    }

    /**
     * Runs NOTIFY's look at the store on a storage thread. Input is held until
     * it is done, so that no command uses the store at the same time.
     */
    <T> void offloadNotify(Callable<T> op, StorageExecutor.Callback<T> callback) {
        submitStorage(op, callback);
    }

    /** Whether something is already using the store for this connection. */
    boolean isStorageBusy() {
        return holds > 0;
    }

    boolean canDeliverUnsolicitedNotify() {
        return authState == AuthState.NONE
                && appendLiteralRemaining <= 0
                && !appendMailboxOpening
                && !appendDiscarding
                && appendWriter == null
                && !inGeneralLiteralContinuation;
    }

    void sendSelectedMailboxUpdates() throws IOException {
        sendMailboxUpdates();
    }

    ImapMetadataFileStore getMetadataFileStore() {
        return metadataFileStore;
    }

    String quoteImapString(String value) {
        StringBuilder sb = new StringBuilder();
        appendNilOrQuoted(sb, value);
        return sb.toString();
    }

    <T> void submitMetadataStorage(final Callable<T> op,
            final StorageExecutor.Callback<T> callback) {
        submitStorage(op, callback);
    }

    private static ImapMetadataFileStore createMetadataStore(MailboxStore s) {
        if (s instanceof MaildirMailboxStore) {
            Path userDir = ((MaildirMailboxStore) s).getUserDirectory();
            if (userDir != null) {
                return new ImapMetadataFileStore(userDir);
            }
        }
        return null;
    }

    /**
     * The tag of the command currently being assembled (which is not yet
     * {@link #currentTag}: that only advances once a command is complete), or
     * {@code "*"} when no tag has been read yet.
     */
    private String inProgressTag() {
        return pendingTagText.isEmpty() ? "*" : pendingTagText;
    }

    /**
     * The tag for the reply to a line that cannot be used. A line in the
     * middle of a SASL exchange ends the exchange, and is answered under
     * the tag of the AUTHENTICATE that began it; otherwise the next line
     * would be read as one more response to it.
     */
    private String tagForBadLine() {
        if (authState != AuthState.NONE) {
            String tag = pendingAuthTag != null ? pendingAuthTag : "*";
            resetAuthState();
            return tag;
        }
        return inProgressTag();
    }

    private void resetSegmentState() {
        segmentByteCount = 0;
        segmentError = null;
    }

    private void resetCommandState() {
        resetSegmentState();
        freshCommand = true;
        pendingTagText = "";
        pendingHasSp = false;
        argsBuilder.setLength(0);
        inGeneralLiteralContinuation = false;
        commandLiteralBytes = 0;
    }

    /**
     * Handles the raw bytes of an APPEND message-body literal: the body
     * of the pre-conversion {@code receiveLiteralData}, minus the "how
     * much do I take from this buffer" arithmetic - {@code slice} is
     * already bounded to at most what {@link #enterLiteral} for this
     * literal still needs, since {@link ByteStreamLexer#enterRaw(long)}
     * tracks that internally.
     */
    private void handleAppendLiteralBytes(ByteBuffer slice) {
        try {
            int toConsume = slice.remaining();
            if (toConsume > 0) {
                if (appendDiscarding) {
                    // The mailbox open (or a buffered write) failed; drain
                    // the client's literal into the void to stay in sync.
                } else if (appendMailboxOpening) {
                    // Opening off-loop: keep the literal bytes that arrive
                    // meanwhile, and write them when the writer is open.
                    byte[] tmp = new byte[toConsume];
                    slice.get(tmp);
                    if (appendPendingData == null) {
                        appendPendingData = new ByteArrayOutputStream();
                    }
                    appendPendingData.write(tmp, 0, tmp.length);
                } else if (appendWriter != null) {
                    byte[] tmp = new byte[toConsume];
                    slice.get(tmp);
                    final ByteBuffer copy = ByteBuffer.wrap(tmp);
                    appendWriter.write(copy,
                            new CompletionHandler<Integer, ByteBuffer>() {
                        @Override
                        public void completed(Integer result,
                                ByteBuffer attachment) {
                            // Chunk accepted by AFC
                        }

                        @Override
                        public void failed(Throwable exc,
                                ByteBuffer attachment) {
                            events().warn("warn.async_append_write_failed").thrown(exc).emit();
                            endpoint.execute(new Runnable() {
                                @Override
                                public void run() {
                                    if (appendLiteralRemaining > 0) {
                                        appendDiscarding = true;
                                    } else {
                                        sendAppendFailure();
                                        resetAppendState();
                                    }
                                }
                            });
                        }
                    });
                } else if (appendDataHandler != null) {
                    appendDataHandler.appendData(appendMailbox, slice);
                } else if (appendMailbox != null) {
                    // Should not reach here for mailbox I/O on the loop;
                    // buffer for safety.
                    byte[] tmp = new byte[toConsume];
                    slice.get(tmp);
                    if (appendPendingData == null) {
                        appendPendingData = new ByteArrayOutputStream();
                    }
                    appendPendingData.write(tmp, 0, tmp.length);
                }

                appendLiteralRemaining -= toConsume;

                if (!appendMailboxOpening && !appendDiscarding
                        && appendWriter == null
                        && appendDataHandler != null
                        && appendDataHandler.wantsPause()
                        && appendLiteralRemaining > 0) {
                    appendDataHandler.setResumeCallback(new AppendResumeTask());
                    appendPaused = true;
                    endpoint.pauseRead();
                    return;
                }
            }

            if (appendLiteralRemaining == 0) {
                if (appendDiscarding) {
                    // Finished draining a failed APPEND; report it now.
                    sendAppendFailure();
                    resetAppendState();
                } else if (appendMailboxOpening) {
                    // All literal buffered but the mailbox is still
                    // opening; the async-open completion callback will
                    // flush and finalise.
                } else {
                    finishAppend();
                }
            }
        } catch (RuntimeException e) {
            events().warn("log.error_processing_data").thrown(e).emit();
        }
    }

    /**
     * Handles the raw bytes of a general-purpose (non-APPEND) literal:
     * the body of the pre-conversion {@code receiveCommandLiteralData},
     * minus the buffer-bound arithmetic (see {@link
     * #handleAppendLiteralBytes(ByteBuffer)}). Once complete, the
     * accumulated bytes are UTF-8 decoded and spliced back into {@code
     * argsBuilder}, exactly as {@code pendingCommand.append(literalStr)}
     * did - structured token scanning then resumes automatically for the
     * rest of this segment (see {@link ByteStreamLexer#enterRaw(long)}),
     * which is what replaces the old code's manual re-entrant {@code
     * LineParser.parse}/{@code receive(buffer)} call.
     */
    private void handleGeneralLiteralBytes(ByteBuffer slice) {
        int toConsume = slice.remaining();
        if (toConsume > 0) {
            byte[] chunk = new byte[toConsume];
            slice.get(chunk);
            try {
                generalLiteralBuffer.write(chunk);
            } catch (IOException e) {
                // ByteArrayOutputStream.write() never actually throws.
            }
            generalLiteralRemaining -= toConsume;
        }
        if (generalLiteralRemaining == 0) {
            String literalStr;
            try {
                literalStr = generalLiteralBuffer.toString(
                        StandardCharsets.UTF_8.name());
            } catch (UnsupportedEncodingException e) {
                literalStr = ""; // UTF-8 is always supported; unreachable
            }
            generalLiteralBuffer = null;
            argsBuilder.append(literalStr);
        }
    }

    // -- Line/literal assembly (RFC 9051 section 4 - command syntax) --

    // RFC 9051 section 2.2 - a complete segment has been lexed: either a
    // literal spec ({@code {nnn}}/{@code {nnn+}}, RFC 7888) that starts a
    // raw escape and awaits more segments, or the true end of a command
    // (or of a bare IDLE DONE / SASL continuation line), which dispatches.
    private void dispatchLine() {
        try {
            dispatchLineNow();
        } finally {
            if (holds > 0) {
                // A command is waiting on storage or the realm: leave what
                // follows it in the buffer until it has been answered.
                lexer.stopAfterLine();
            }
        }
    }

    private void dispatchLineNow() {
        try {
            if (segmentError != null) {
                String err = segmentError;
                String tag = tagForBadLine();
                resetCommandState();
                sendTaggedBad(tag, err);
                return;
            }

            // RFC 7888 / RFC 9051 section 4.3: a literal spec only ever
            // appears immediately before this CRLF, whether this is the
            // first segment of a fresh command or a continuation after a
            // prior general literal (mirrors parseLiteralSpec() being
            // checked in both the fresh-line and pendingCommand-continuation
            // branches of the pre-conversion processLine()).
            long[] literalSpec = parseLiteralSpec(argsBuilder.toString());
            boolean isAppend = !inGeneralLiteralContinuation
                    && literalSpec != null && isAppendCommandWord();
            if (literalSpec != null && !isAppend) {
                // Literals are held in memory while the command is read, so
                // all those of one command share a budget, a small one until
                // the client has logged in
                long budget = server.getMaxLiteralSize();
                if (state == ImapState.NOT_AUTHENTICATED
                        && budget > MAX_PRE_AUTH_LITERAL_BYTES) {
                    budget = MAX_PRE_AUTH_LITERAL_BYTES;
                }
                if (literalSpec[0] > budget - commandLiteralBytes) {
                    String tag = (inGeneralLiteralContinuation
                            || pendingHasSp)
                            ? inProgressTag() : "*";
                    resetCommandState();
                    sendTaggedNo(tag, L10N.getString("imap.err.literal_too_large"));
                    closeIfLiteralAlreadySent(literalSpec[1] != 0);
                    return;
                }
                int braceIdx = argsBuilder.lastIndexOf("{");
                argsBuilder.setLength(braceIdx);
                commandLiteralBytes += literalSpec[0];
                inGeneralLiteralContinuation = true;
                startGeneralLiteral(literalSpec[0], literalSpec[1] != 0);
                resetSegmentState();
                return;
            }

            inGeneralLiteralContinuation = false;
            dispatchAssembledCommand();
        } catch (IOException e) {
            events().warn("log.error_processing_data").thrown(e).emit();
        }
    }

    // Reassembly is complete for this logical command (no trailing literal
    // spec on the just-finished segment): reconstruct what the old
    // whole-line decode would have produced, and run the exact same
    // idling/SASL/tag/command dispatch it did.
    private void dispatchAssembledCommand() throws IOException {
        String tag = pendingTagText;
        boolean hadSp = pendingHasSp;
        String args = argsBuilder.toString();
        String line = hadSp ? (tag + " " + args) : tag;
        resetCommandState();

        if (line.isEmpty()) {
            return;
        }

        if (LOGGER.isLoggable(Level.FINEST)) {
            String msg = L10N.getString("log.imap_command");
            msg = MessageFormat.format(msg, loggableLine(line));
            LOGGER.finest(msg);
        }

        if (idling && line.equalsIgnoreCase("DONE")) {
            handleIdleDone();
            return;
        }
        if (authState != AuthState.NONE) {
            processSASLResponse(line);
            return;
        }

        if (!hadSp || tag.isEmpty()) {
            sendTaggedBad("*", L10N.getString("imap.err.missing_tag"));
            return;
        }
        if (!isValidTag(tag)) {
            sendTaggedBad("*", L10N.getString("imap.err.invalid_tag"));
            return;
        }
        currentTag = tag;

        if (!utf8AcceptEnabled && containsNonAscii(args)) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_command_encoding"));
            resetCommandState();
            return;
        }

        int spaceIndex = args.indexOf(' ');
        String command;
        String arguments;
        if (spaceIndex > 0) {
            command = args.substring(0, spaceIndex).toUpperCase(Locale.ENGLISH);
            arguments = args.substring(spaceIndex + 1);
        } else {
            command = args.toUpperCase(Locale.ENGLISH);
            arguments = "";
        }

        try {
            dispatchCommand(tag, command, arguments);
        } catch (Exception e) {
            events().error("warn.error_processing_imap_command")
                    .attr("command", command)
                    .thrown(e).emit();
            sendTaggedNo(tag, L10N.getString("imap.err.internal_error"));
        }
    }

    /**
     * Parses a literal specifier at the end of an assembled segment.
     * Returns {@code [size, nonSync]} where nonSync is 1 for {N+} and 0
     * for {N}, or null if no literal specifier is present.
     */
    private long[] parseLiteralSpec(String text) {
        if (!text.endsWith("}")) {
            return null;
        }
        int braceStart = text.lastIndexOf('{');
        if (braceStart < 0) {
            return null;
        }
        String spec = text.substring(braceStart + 1, text.length() - 1);
        boolean nonSync = spec.endsWith("+");
        if (nonSync) {
            spec = spec.substring(0, spec.length() - 1);
        }
        try {
            long size = Long.parseLong(spec);
            if (size < 0) {
                return null;
            }
            // RFC 7888: LITERAL- only allows non-sync for <= 4096 bytes
            if (nonSync && size > 4096) {
                return null;
            }
            return new long[]{size, nonSync ? 1 : 0};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Tests whether the command word assembled so far in {@code
     * argsBuilder} is APPEND (which handles its own literal via the
     * specialized binary data path, so the generic literal interruption
     * below must not intercept it).
     */
    private boolean isAppendCommandWord() {
        int sp = argsBuilder.indexOf(" ");
        String word = sp >= 0 ? argsBuilder.substring(0, sp) : argsBuilder.toString();
        return "APPEND".equalsIgnoreCase(word);
    }

    /**
     * Begins consuming a general-purpose literal for command assembly.
     * Sends a continuation request for synchronizing literals.
     */
    private void startGeneralLiteral(long size, boolean nonSync) throws IOException {
        generalLiteralRemaining = size;
        generalLiteralBuffer = new ByteArrayOutputStream((int) Math.min(size, 8192));
        if (!nonSync) {
            sendContinuation(L10N.getString("imap.ready_for_literal"));
        }
        lexer.enterLiteral(size);
    }

    // -- Transport helpers --

    private void closeEndpoint() {
        try {
            if (sessionSpan != null && !sessionSpan.isEnded()) {
                if (state == ImapState.LOGOUT) {
                    endSessionSpan("Connection closed");
                } else {
                    endSessionSpanError("Connection closed unexpectedly");
                }
            }

            offloadCloseMailboxAndStore();
        } finally {
            if (endpoint != null) {
                endpoint.close();
            }
        }
    }

    // -- Realm --

    private Realm getRealm() {
        if (realm == null) {
            Realm serverRealm = server.getRealm();
            if (serverRealm != null) {
                SelectorLoop loop = endpoint.getSelectorLoop();
                if (loop != null) {
                    realm = serverRealm.forSelectorLoop(loop);
                } else {
                    realm = serverRealm;
                }
            }
        }
        return realm;
    }

    // -- Greeting (RFC 9051 section 7.1) --

    // RFC 9051 section 7.1 - server greeting (OK, PREAUTH, or BYE)
    private void sendGreeting() throws IOException {
        clientConnected = server.openApplicationSession();
        if (clientConnected != null) {
            clientConnected.connected(new ConnectedStateImpl(), endpoint);
        } else {
            sendUntagged("OK [CAPABILITY " + getAdvertisedCapabilities() + "] "
                    + L10N.getString("imap.greeting"));
        }
    }

    // -- Telemetry --

    private void initConnectionTrace() {
        TelemetryConfig telemetryConfig = endpoint.getTelemetryConfig();
        if (telemetryConfig == null) {
            return;
        }
        String spanName = L10N.getString("telemetry.imap_connection");
        Trace trace = telemetryConfig.createTrace(spanName, SpanKind.SERVER);
        endpoint.setTrace(trace);

        if (trace != null) {
            Span rootSpan = trace.getRootSpan();
            rootSpan.addAttribute("net.transport", "ip_tcp");
            rootSpan.addAttribute("net.peer.ip",
                    endpoint.getRemoteAddress().toString());
            rootSpan.addAttribute("rpc.system", "imap");
        }
    }

    private void startSessionSpan() {
        Trace trace = endpoint.getTrace();
        if (trace == null) {
            return;
        }

        String spanName = L10N.getString("telemetry.imap_session");
        sessionSpan = trace.startSpan(spanName, SpanKind.SERVER);
    }

    // RFC 9051 section 5.4: a logged-in session may be left alone for at
    // least 30 minutes
    private void loggedIn() {
        endpoint.setIdleTimeout(server.getIdleTimeoutMs(), null);
    }

    private void startAuthenticatedSpan(String username, String mechanism) {
        loggedIn();
        Trace trace = endpoint.getTrace();
        if (trace == null) {
            return;
        }

        String spanName = L10N.getString("telemetry.imap_authenticated");
        authenticatedSpan = trace.startSpan(spanName, SpanKind.INTERNAL);

        if (authenticatedSpan != null) {
            authenticatedSpan.addAttribute("enduser.id", username);
            authenticatedSpan.addAttribute("imap.auth.mechanism", mechanism);
        }

        addSessionAttribute("enduser.id", username);
        addSessionAttribute("imap.auth.mechanism", mechanism);
        addSessionEvent("AUTHENTICATED");
    }

    private void endSessionSpan(String message) {
        if (authenticatedSpan != null && !authenticatedSpan.isEnded()) {
            authenticatedSpan.setStatusOk();
            authenticatedSpan.end();
        }

        if (sessionSpan == null || sessionSpan.isEnded()) {
            return;
        }

        if (message != null) {
            sessionSpan.addAttribute("imap.result", message);
        }
        sessionSpan.setStatusOk();
        sessionSpan.end();
    }

    private void endSessionSpanError(String message) {
        if (authenticatedSpan != null && !authenticatedSpan.isEnded()) {
            authenticatedSpan.setStatusError(message);
            authenticatedSpan.end();
        }

        if (sessionSpan == null || sessionSpan.isEnded()) {
            return;
        }

        sessionSpan.setStatusError(message);
        sessionSpan.end();
    }

    private void addSessionAttribute(String key, String value) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            sessionSpan.addAttribute(key, value);
        }
    }

    private void addSessionAttribute(String key, long value) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            sessionSpan.addAttribute(key, value);
        }
    }

    private void addSessionAttribute(String key, boolean value) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            sessionSpan.addAttribute(key, value);
        }
    }

    private void addSessionEvent(String name) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            sessionSpan.addEvent(name);
        }
    }

    private void recordSessionException(Throwable exception) {
        if (sessionSpan != null && !sessionSpan.isEnded()
                && exception != null) {
            sessionSpan.recordExceptionWithCategory(exception);
        }
    }

    // RFC 9051 section 2.2.1 - tag validation (1*<any ASTRING-CHAR except "+">)
    private boolean isValidTag(String tag) {
        if (tag.isEmpty() || tag.equals("*") || tag.equals("+")) {
            return false;
        }
        for (int i = 0; i < tag.length(); i++) {
            char c = tag.charAt(i);
            if (c <= 0x1f || c >= 0x7f || c == '(' || c == ')' || c == '{'
                    || c == ' ' || c == '%' || c == '*' || c == '"'
                    || c == '\\') {
                return false;
            }
        }
        return true;
    }

    // RFC 9051 section 3 - state-based command dispatch
    private void dispatchCommand(String tag, String command, String args)
            throws IOException {
        switch (command) {
            case "CAPABILITY":
                handleCapability(tag);
                return;
            case "ID":
                handleId(tag, args);
                return;
            case "NOOP":
                handleNoop(tag);
                return;
            case "LOGOUT":
                handleLogout(tag);
                return;
            default:
                break;
        }

        switch (state) {
            case NOT_AUTHENTICATED:
                dispatchNotAuthenticatedCommand(tag, command, args);
                break;
            case AUTHENTICATED:
                dispatchAuthenticatedCommand(tag, command, args);
                break;
            case SELECTED:
                dispatchSelectedCommand(tag, command, args);
                break;
            case LOGOUT:
                sendTaggedBad(tag, L10N.getString("imap.err.logging_out"));
                break;
        }
    }

    // RFC 9051 section 6.2 - NOT_AUTHENTICATED state commands
    private void dispatchNotAuthenticatedCommand(String tag, String command,
            String args) throws IOException {
        switch (command) {
            case "STARTTLS":
                handleStartTLS(tag);
                break;
            case "AUTHENTICATE":
                handleAuthenticate(tag, args);
                break;
            case "LOGIN":
                handleLogin(tag, args);
                break;
            default:
                sendTaggedBad(tag, MessageFormat.format(
                        L10N.getString("imap.err.unknown_command"), command));
        }
    }

    // RFC 9051 section 6.3 - AUTHENTICATED state commands
    private void dispatchAuthenticatedCommand(String tag, String command,
            String args) throws IOException {
        switch (command) {
            case "SELECT":
                handleSelect(tag, args, false);
                break;
            case "EXAMINE":
                handleSelect(tag, args, true);
                break;
            case "CREATE":
                handleCreate(tag, args);
                break;
            case "DELETE":
                handleDelete(tag, args);
                break;
            case "RENAME":
                handleRename(tag, args);
                break;
            case "SUBSCRIBE":
                handleSubscribe(tag, args);
                break;
            case "UNSUBSCRIBE":
                handleUnsubscribe(tag, args);
                break;
            case "LIST":
                handleList(tag, args);
                break;
            case "LSUB":
                handleLsub(tag, args);
                break;
            case "NAMESPACE":
                handleNamespace(tag);
                break;
            case "STATUS":
                handleStatus(tag, args);
                break;
            case "APPEND":
                handleAppend(tag, args);
                break;
            case "IDLE":
                handleIdle(tag);
                break;
            case "ENABLE":
                handleEnable(tag, args);
                break;
            case "NOTIFY":
                notifySupport.handleNotify(tag, args);
                break;
            case "GETMETADATA":
                metadataSupport.handleGetMetadata(tag, args);
                break;
            case "SETMETADATA":
                metadataSupport.handleSetMetadata(tag, args);
                break;
            case "GETQUOTA":
                handleGetQuota(tag, args);
                break;
            case "GETQUOTAROOT":
                handleGetQuotaRoot(tag, args);
                break;
            case "SETQUOTA":
                handleSetQuota(tag, args);
                break;
            case "COMPRESS":
                handleCompress(tag, args);
                break;
            default:
                sendTaggedBad(tag, MessageFormat.format(
                        L10N.getString("imap.err.unknown_command"), command));
        }
    }

    // RFC 9051 section 6.4 - SELECTED state commands
    private void dispatchSelectedCommand(String tag, String command, String args)
            throws IOException {
        switch (command) {
            case "SELECT":
                handleSelect(tag, args, false);
                break;
            case "EXAMINE":
                handleSelect(tag, args, true);
                break;
            case "CREATE":
                handleCreate(tag, args);
                break;
            case "DELETE":
                handleDelete(tag, args);
                break;
            case "RENAME":
                handleRename(tag, args);
                break;
            case "SUBSCRIBE":
                handleSubscribe(tag, args);
                break;
            case "UNSUBSCRIBE":
                handleUnsubscribe(tag, args);
                break;
            case "LIST":
                handleList(tag, args);
                break;
            case "LSUB":
                handleLsub(tag, args);
                break;
            case "NAMESPACE":
                handleNamespace(tag);
                break;
            case "STATUS":
                handleStatus(tag, args);
                break;
            case "APPEND":
                handleAppend(tag, args);
                break;
            case "IDLE":
                handleIdle(tag);
                break;
            case "ENABLE":
                handleEnable(tag, args);
                break;
            case "NOTIFY":
                notifySupport.handleNotify(tag, args);
                break;
            case "GETMETADATA":
                metadataSupport.handleGetMetadata(tag, args);
                break;
            case "SETMETADATA":
                metadataSupport.handleSetMetadata(tag, args);
                break;
            case "GETQUOTA":
                handleGetQuota(tag, args);
                break;
            case "GETQUOTAROOT":
                handleGetQuotaRoot(tag, args);
                break;
            case "SETQUOTA":
                handleSetQuota(tag, args);
                break;
            case "CLOSE":
                handleClose(tag);
                break;
            case "UNSELECT":
                handleUnselect(tag);
                break;
            case "EXPUNGE":
                handleExpunge(tag);
                break;
            case "SEARCH":
                handleSearch(tag, args, false);
                break;
            case "SORT":
                handleSort(tag, args, false);
                break;
            case "THREAD":
                handleThread(tag, args, false);
                break;
            case "UID":
                handleUid(tag, args);
                break;
            case "FETCH":
                handleFetch(tag, args, false);
                break;
            case "STORE":
                handleStore(tag, args, false);
                break;
            case "COPY":
                handleCopy(tag, args, false);
                break;
            case "MOVE":
                handleMove(tag, args, false);
                break;
            case "COMPRESS":
                handleCompress(tag, args);
                break;
            default:
                sendTaggedBad(tag, MessageFormat.format(
                        L10N.getString("imap.err.unknown_command"), command));
        }
    }

    // -- Any-state commands (RFC 9051 section 6.1) --

    // RFC 9051 section 6.1.1 - CAPABILITY command
    private void handleCapability(String tag) throws IOException {
        sendUntagged("CAPABILITY " + getAdvertisedCapabilities());
        sendTaggedOk(tag, L10N.getString("imap.capability_complete"));
    }

    // RFC 4978 - COMPRESS DEFLATE
    private void handleCompress(String tag, String args) throws IOException {
        if (!server.isEnableCOMPRESS()) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.unknown_command"), "COMPRESS"));
            return;
        }
        if (deflateLayer != null) {
            sendTaggedNo(tag, L10N.getString("imap.err.compress_active"));
            return;
        }
        if (args == null || !args.trim().equalsIgnoreCase("DEFLATE")) {
            sendTaggedBad(tag, L10N.getString("imap.err.compress_syntax"));
            return;
        }
        // RFC 4978 section 3.1 - OK must not be compressed
        sendTaggedOk(tag, L10N.getString("imap.compress_active"));
        deflateLayer = new ImapDeflateLayer(server.getMaxLineLength());
    }

    private String getAdvertisedCapabilities() {
        return server.getCapabilities(
                state != ImapState.NOT_AUTHENTICATED,
                endpoint.isSecure(),
                deflateLayer != null);
    }

    // RFC 2971 - ID command
    private void handleId(String tag, String args) throws IOException {
        if (args != null && LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.client_id"), args));
        }
        Map<String, String> fields = server.getServerIdFields();
        StringBuilder sb = new StringBuilder("ID (");
        if (fields == null || fields.isEmpty()) {
            sb.append("\"name\" \"gumdrop\" \"version\" \"")
              .append(getServerVersion()).append('"');
        } else {
            boolean first = true;
            for (Map.Entry<String, String> entry
                    : fields.entrySet()) {
                if (!first) {
                    sb.append(' ');
                }
                sb.append('"').append(entry.getKey()).append("\" ");
                if (entry.getValue() == null) {
                    sb.append("NIL");
                } else {
                    sb.append('"').append(entry.getValue()).append('"');
                }
                first = false;
            }
        }
        sb.append(')');
        sendUntagged(sb.toString());
        sendTaggedOk(tag, L10N.getString("imap.id_complete"));
    }

    private String getServerVersion() {
        Package pkg = getClass().getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null) {
            return pkg.getImplementationVersion();
        }
        return "1.0";
    }

    // RFC 9051 section 6.1.2 - NOOP command
    private void handleNoop(final String tag) throws IOException {
        reportMailboxChanges(new Runnable() {
            @Override
            public void run() {
                try {
                    sendTaggedOk(tag, L10N.getString("imap.noop_complete"));
                } catch (IOException e) {
                    LOGGER.log(Level.FINE,
                            L10N.getString("debug.error_sending_idle_updates"), e);
                }
            }
        });
    }

    /** Takes a change another view of this user's mail has made. */
    private void changed(MailboxChange change) {
        if (disconnected) {
            return;
        }
        try {
            notifySupport.changed(change);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.error_sending_idle_updates"), e);
        }
        if (change.getUniqueId() == null) {
            return;
        }
        if (selectedMailbox == null) {
            // a SELECT in progress may or may not see it: keep it
            if (holds == 0) {
                return;
            }
        } else if (!change.getMailboxName().equals(selectedMailbox.getName())) {
            return;
        }
        if (pendingChanges.size() >= MAX_PENDING_CHANGES) {
            pendingChanges.clear();
            try {
                sendUntagged("BYE " + L10N.getString("imap.err.too_many_changes"));
            } catch (IOException e) {
                LOGGER.log(Level.FINE,
                        L10N.getString("debug.error_sending_idle_updates"), e);
            }
            endpoint.close();
            return;
        }
        pendingChanges.add(change);
        reportIfUnasked();
    }

    /**
     * Reports what is waiting for the selected mailbox if the client is to be
     * told now: during IDLE, or if NOTIFY asked and nothing is in progress.
     */
    private void reportIfUnasked() {
        if (holds == 0 && !pendingChanges.isEmpty() && selectedMailbox != null
                && (idling || (notifySupport.wantsSelectedUpdates()
                        && canDeliverUnsolicitedNotify()))) {
            reportMailboxChanges(null);
        }
    }

    /** The connection may have stopped being busy: send what was waiting. */
    private void deliverWaiting() {
        if (!disconnected) {
            reportIfUnasked();
            notifySupport.flush();
        }
    }

    /**
     * Brings the selected mailbox's view up to date with what is waiting,
     * tells the client, then runs {@code then}. Only for a point at which the
     * protocol allows message numbers to change: IDLE, or a NOOP.
     */
    private void reportMailboxChanges(final Runnable then) {
        final Mailbox mailbox = selectedMailbox;
        if (mailbox == null || pendingChanges.isEmpty()) {
            tellClient(mailbox, Collections.<String>emptySet());
            if (then != null) {
                then.run();
            }
            return;
        }
        final List<MailboxChange> batch = new ArrayList<MailboxChange>(pendingChanges);
        pendingChanges.clear();
        submitStorage(new Callable<Set<String>>() {
            @Override
            public Set<String> call() {
                Set<String> flagged = new HashSet<String>();
                for (MailboxChange change : batch) {
                    try {
                        if (mailbox.apply(change)
                                && change.getType() == MailboxChange.Type.FLAGS_CHANGED) {
                            flagged.add(change.getUniqueId());
                        }
                    } catch (IOException e) {
                        LOGGER.log(Level.WARNING,
                                L10N.getString("warn.failed_apply_change"), e);
                    }
                }
                return flagged;
            }
        }, new StorageExecutor.Callback<Set<String>>() {
            @Override
            public void completed(Set<String> flagged) {
                if (mailbox == selectedMailbox) {
                    tellClient(mailbox, flagged);
                }
                if (idling && !pendingChanges.isEmpty()) {
                    reportMailboxChanges(then);
                } else if (then != null) {
                    then.run();
                }
            }

            @Override
            public void failed(Throwable error) {
                LOGGER.log(Level.WARNING, L10N.getString("warn.failed_apply_change"), error);
                if (then != null) {
                    then.run();
                }
            }
        });
    }

    /** Untagged EXPUNGE and EXISTS for the view, then FETCH for new flags. */
    private void tellClient(Mailbox mailbox, Set<String> flagged) {
        if (mailbox == null) {
            return;
        }
        try {
            sendMailboxUpdates();
            if (!flagged.isEmpty()) {
                int count = mailbox.getMessageCount();
                for (int i = 1; i <= count; i++) {
                    if (flagged.contains(mailbox.getUniqueId(i))) {
                        sendUntagged(i + " FETCH (FLAGS ("
                                + formatFlags(mailbox.getFlags(i)) + "))");
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.error_sending_idle_updates"), e);
        }
    }

    // RFC 9051 section 6.1.3 - LOGOUT command
    private void handleLogout(String tag) throws IOException {
        state = ImapState.LOGOUT;
        addSessionEvent("LOGOUT");
        endSessionSpan("LOGOUT");
        sendUntagged("BYE " + L10N.getString("imap.goodbye"));
        sendTaggedOk(tag, L10N.getString("imap.logout_complete"));
        closeEndpoint();
    }

    // -- NOT_AUTHENTICATED commands (RFC 9051 section 6.2) --

    // RFC 9051 section 6.2.1 - STARTTLS command
    private void handleStartTLS(String tag) throws IOException {
        if (endpoint.isSecure()) {
            sendTaggedBad(tag, L10N.getString("imap.err.already_tls"));
            return;
        }

        if (!server.isSTARTTLSAvailable()) {
            sendTaggedNo(tag, L10N.getString("imap.err.starttls_unavailable"));
            return;
        }

        addSessionEvent("STARTTLS");
        addSessionAttribute("net.transport.security", "TLS");

        sendTaggedOk(tag, L10N.getString("imap.starttls_begin"));
        try {
            endpoint.startTLS();
            starttlsUsed = true;
            // Whatever followed the command in the clear was not protected
            // by TLS, and may have been put there by someone else: it is
            // dropped, whether it is still in the buffer or held back.
            retained = null;
            dropInput = true;
            lexer.stopAfterLine();
        } catch (IOException e) {
            events().error("warn.failed_init_tls").thrown(e).emit();
            closeEndpoint();
        }
    }

    // RFC 9051 section 6.2.3 - LOGIN command
    private void handleLogin(String tag, String args) throws IOException {
        if (!endpoint.isSecure() && !server.isAllowPlaintextLogin()) {
            sendTaggedNo(tag, "[PRIVACYREQUIRED] "
                    + L10N.getString("imap.err.login_disabled"));
            return;
        }

        String[] parts = parseQuotedStrings(args, 2);
        if (parts == null || parts.length < 2) {
            sendTaggedBad(tag, L10N.getString("imap.err.login_syntax"));
            return;
        }
        if (server.isAuthLockedOut(endpoint.getRemoteAddress())) {
            sendTaggedNo(tag, "[UNAVAILABLE] " + L10N.getString("imap.err.auth_locked"));
            return;
        }

        final String username = parts[0];
        final String password = parts[1];

        authenticateUserAsync(username, password, new StorageExecutor.Callback<Boolean>() {
            @Override
            public void completed(Boolean authenticated) {
                if (!authenticated) {
                    sendLoginFailed(tag);
                    return;
                }
                authenticatedUser = username;
                try {
                    // Opening the mail store is blocking disk I/O; offload it
                    // (via proceed() when a handler is set, or directly
                    // otherwise) and send the completion reply on the loop
                    // thread once the store is open.
                    openMailStoreAsync(username, "PASSWORD", tag, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                sendTaggedOk(tag, "[CAPABILITY "
                                        + getAdvertisedCapabilities()
                                        + "] " + L10N.getString("imap.login_complete"));
                            } catch (IOException e) {
                                events().warn("warn.failed_send_login_completion").thrown(e).emit();
                            }
                        }
                    });
                } catch (IOException e) {
                    events().warn("warn.failed_open_mail_store").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable t) {
                events().warn("warn.login_auth_check_failed").thrown(t).emit();
                sendLoginFailed(tag);
            }
        });
    }

    private void sendLoginFailed(String tag) {
        server.recordAuthFailure(endpoint.getRemoteAddress(), null);
        try {
            sendTaggedNo(tag, "[AUTHENTICATIONFAILED] "
                    + L10N.getString("imap.err.auth_failed"));
            closeIfTooManyFailures();
        } catch (IOException e) {
            events().warn("warn.failed_send_login_failure").thrown(e).emit();
        }
    }

    /**
     * Counts a failed login and, once the connection has made as many as the
     * listener allows, says goodbye and closes it, so that guessing has to
     * pay for a new connection each time.
     */
    private void closeIfLiteralAlreadySent(boolean nonSync) {
        if (nonSync) {
            // The client did not wait for a go-ahead, so its data is on the
            // way and would be read as commands: end the connection
            try {
                sendUntagged("BYE " + L10N.getString("imap.err.literal_too_large"));
            } catch (IOException e) {
                events().warn("log.error_processing_data").thrown(e).emit();
            }
            closeEndpoint();
        }
    }

    private void closeIfTooManyFailures() throws IOException {
        failedAuthAttempts++;
        int limit = server.getMaxLoginAttempts();
        if (limit > 0 && failedAuthAttempts >= limit) {
            sendUntagged("BYE " + L10N.getString("imap.err.too_many_failed_logins"));
            closeEndpoint();
        }
    }

    // RFC 9051 section 6.2.2 - AUTHENTICATE command (SASL, RFC 4422)
    private void handleAuthenticate(String tag, String args) throws IOException {
        String mechanism;
        String initialResponse = null;
        int spaceIndex = args.indexOf(' ');
        if (spaceIndex > 0) {
            mechanism = args.substring(0, spaceIndex)
                    .toUpperCase(Locale.ENGLISH);
            initialResponse = args.substring(spaceIndex + 1);
            if (initialResponse.equals("=")) {
                initialResponse = "";
            }
        } else {
            mechanism = args.toUpperCase(Locale.ENGLISH);
        }

        if (server.isAuthLockedOut(endpoint.getRemoteAddress())) {
            sendTaggedNo(tag, "[UNAVAILABLE] " + L10N.getString("imap.err.auth_locked"));
            return;
        }

        pendingAuthTag = tag;

        SaslMechanism mech = SaslMechanism.fromName(mechanism);
        if (mech == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.unsupported_mechanism"));
            return;
        }

        if (mech.requiresTLS() && !endpoint.isSecure()) {
            sendTaggedNo(tag, "[PRIVACYREQUIRED] "
                    + L10N.getString("imap.err.tls_required"));
            return;
        }

        switch (mech) {
            case PLAIN:
                handleAuthPLAIN(initialResponse);
                break;
            case LOGIN:
                handleAuthLOGIN(initialResponse);
                break;
            case SCRAM_SHA_256:
                handleAuthSCRAM(initialResponse);
                break;
            case OAUTHBEARER:
                handleAuthOAUTHBEARER(initialResponse);
                break;
            case GSSAPI:
                handleAuthGSSAPI(initialResponse);
                break;
            case EXTERNAL:
                handleAuthEXTERNAL(initialResponse);
                break;
            default:
                sendTaggedNo(tag, L10N.getString("imap.err.unsupported_mechanism"));
        }
    }

    // -- SASL handlers (RFC 4422, RFC 4959 initial response) --

    // RFC 4616 - SASL PLAIN mechanism
    private void handleAuthPLAIN(String initialResponse) throws IOException {
        if (initialResponse == null) {
            authState = AuthState.PLAIN_RESPONSE;
            sendContinuation("");
        } else {
            processPlainCredentials(initialResponse);
        }
    }

    // SASL LOGIN mechanism (draft-murchison-sasl-login)
    private void handleAuthLOGIN(String initialResponse) throws IOException {
        if (initialResponse != null && !initialResponse.isEmpty()) {
            try {
                pendingAuthUsername = SaslUtils.decodeBase64ToString(
                        initialResponse);
                authState = AuthState.LOGIN_PASSWORD;
                sendContinuation(SaslUtils.encodeBase64("Password:"));
            } catch (IllegalArgumentException e) {
                authFailed();
            }
        } else {
            authState = AuthState.LOGIN_USERNAME;
            sendContinuation(SaslUtils.encodeBase64("Username:"));
        }
    }

    // RFC 5802 - SASL SCRAM-SHA-* mechanism
    private void handleAuthSCRAM(String initialResponse) throws IOException {
        Realm realm = getRealm();
        if (realm == null) {
            sendTaggedNo(pendingAuthTag,
                    L10N.getString("imap.err.auth_not_configured"));
            return;
        }

        if (initialResponse != null && !initialResponse.isEmpty()) {
            processScramClientFirst(initialResponse);
        } else {
            authState = AuthState.SCRAM_INITIAL;
            sendContinuation("");
        }
    }

    // RFC 7628 - SASL OAUTHBEARER mechanism
    private void handleAuthOAUTHBEARER(String initialResponse)
            throws IOException {
        if (initialResponse == null || initialResponse.isEmpty()) {
            authState = AuthState.OAUTH_RESPONSE;
            sendContinuation("");
        } else {
            processOAuthBearerCredentials(initialResponse);
        }
    }

    // RFC 4752 - SASL GSSAPI mechanism (Kerberos V5)
    private void handleAuthGSSAPI(String initialResponse) throws IOException {
        GssapiServer gssapiServer = server.getGSSAPIServer();
        if (gssapiServer == null) {
            sendTaggedNo(pendingAuthTag,
                    L10N.getString("imap.err.gssapi_unavailable"));
            return;
        }
        try {
            gssapiExchange = gssapiServer.createExchange();
        } catch (IOException e) {
            events().warn("warn.gssapi_exchange_failed").thrown(e).emit();
            sendTaggedNo(pendingAuthTag,
                    L10N.getString("imap.err.gssapi_unavailable"));
            return;
        }
        authState = AuthState.GSSAPI_EXCHANGE;
        if (initialResponse != null && !initialResponse.isEmpty()) {
            processGSSAPIToken(initialResponse);
        } else {
            sendContinuation("");
        }
    }

    // RFC 4752 section 3.1 - processes a GSSAPI token exchange step
    private void processGSSAPIToken(String line) throws IOException {
        try {
            byte[] clientToken = SaslUtils.decodeBase64(line);
            byte[] responseToken = gssapiExchange.acceptToken(clientToken);

            if (gssapiExchange.isContextEstablished()) {
                byte[] challenge =
                        gssapiExchange.generateSecurityLayerChallenge();
                String encoded = SaslUtils.encodeBase64(challenge);
                sendContinuation(encoded);
                return;
            }

            if (responseToken != null && responseToken.length > 0) {
                String encoded = SaslUtils.encodeBase64(responseToken);
                sendContinuation(encoded);
            } else {
                sendContinuation("");
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.gssapi_token_rejected"), e);
            authFailed();
        } catch (IllegalArgumentException e) {
            authFailed();
        }
    }

    // RFC 4752 section 3.1 para 7-8 - processes the security layer response
    private void processGSSAPISecurityLayer(String line) throws IOException {
        try {
            byte[] wrapped = SaslUtils.decodeBase64(line);
            String gssName =
                    gssapiExchange.validateSecurityLayerResponse(wrapped);
            final String principal = gssName;
            Realm realm = getRealm();
            if (realm == null) {
                gssapiAuthenticated(null, principal);
                return;
            }
            realm.mapKerberosPrincipal(gssName,
                    awaiting(new StorageExecutor.Callback<String>() {
                @Override
                public void completed(String localUser) {
                    gssapiAuthenticated(localUser, principal);
                }

                @Override
                public void failed(Throwable cause) {
                    LOGGER.log(Level.FINE, L10N.getString("debug.gssapi_security_layer_failed"), cause);
                    authFailedQuietly();
                }
            }));
        } catch (IOException e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.gssapi_security_layer_failed"), e);
            authFailed();
        } catch (IllegalArgumentException e) {
            authFailed();
        }
    }

    /** GSSAPI succeeded; {@code localUser} is the realm's mapping, or null to strip the Kerberos realm. */
    private void gssapiAuthenticated(String localUser, String gssName) {
        if (localUser == null) {
            localUser = gssName;
            int atIndex = localUser.indexOf('@');
            if (atIndex > 0) {
                localUser = localUser.substring(0, atIndex);
            }
        }
        try {
            openMailStoreThenAuthOk(localUser, "GSSAPI");
        } catch (IOException e) {
            events().warn("warn.failed_complete_gssapi").thrown(e).emit();
            authFailedQuietly();
        }
    }

    /** {@link #authFailed()} for callbacks, which cannot throw. */
    private void authFailedQuietly() {
        try {
            authFailed();
        } catch (IOException e) {
            events().warn("warn.failed_send_auth_failed").thrown(e).emit();
        }
    }

    // RFC 4422 Appendix A - SASL EXTERNAL mechanism (TLS client cert)
    private void handleAuthEXTERNAL(String initialResponse) throws IOException {
        String authzid = null;
        if (initialResponse != null && !initialResponse.isEmpty()) {
            try {
                byte[] decoded = Base64.getDecoder()
                        .decode(initialResponse);
                String authzidParam = new String(decoded,
                        StandardCharsets.US_ASCII);
                if (!authzidParam.isEmpty()) {
                    authzid = authzidParam;
                }
            } catch (IllegalArgumentException e) {
                sendTaggedBad(pendingAuthTag,
                        L10N.getString("imap.err.invalid_base64"));
                return;
            }
        }

        SaslUtils.authenticateExternal(endpoint, getRealm(), authzid,
                new RealmCallback<Realm.CertificateAuthenticationResult>() {
            @Override
            public void completed(Realm.CertificateAuthenticationResult result) {
                if (result == null || !result.valid) {
                    authFailedQuietly();
                    return;
                }
                try {
                    openMailStoreThenAuthOk(result.username, "EXTERNAL");
                } catch (IOException e) {
                    events().warn("warn.failed_complete_external").thrown(e).emit();
                    authFailedQuietly();
                }
            }

            @Override
            public void failed(Throwable cause) {
                events().warn("warn.auth_external_error").thrown(cause).emit();
                authFailedQuietly();
            }
        });
    }

    // -- SASL response processing --

    private void processSASLResponse(String line) throws IOException {
        if (line.equals("*")) {
            sendTaggedBad(pendingAuthTag, L10N.getString("imap.auth_aborted"));
            resetAuthState();
            return;
        }

        switch (authState) {
            case PLAIN_RESPONSE:
                processPlainCredentials(line);
                break;
            case LOGIN_USERNAME:
                processLoginUsername(line);
                break;
            case LOGIN_PASSWORD:
                processLoginPassword(line);
                break;
            case SCRAM_INITIAL:
                processScramClientFirst(line);
                break;
            case SCRAM_FINAL:
                processScramClientFinal(line);
                break;
            case OAUTH_RESPONSE:
                processOAuthBearerCredentials(line);
                break;
            case GSSAPI_EXCHANGE:
                if (gssapiExchange != null
                        && gssapiExchange.isContextEstablished()) {
                    processGSSAPISecurityLayer(line);
                } else {
                    processGSSAPIToken(line);
                }
                break;
            default:
                authFailed();
        }
    }

    private void processPlainCredentials(String credentials) throws IOException {
        try {
            byte[] decoded = SaslUtils.decodeBase64(credentials);
            String[] parts = SaslUtils.parsePlainCredentials(decoded);
            final String username = SaslUtils.plainAuthenticationId(parts);
            if (username == null) {
                // acting as another user is not supported
                authFailed();
                return;
            }
            String password = parts[2];

            authenticateUserAsync(username, password, new StorageExecutor.Callback<Boolean>() {
                @Override
                public void completed(Boolean authenticated) {
                    try {
                        if (authenticated) {
                            openMailStoreThenAuthOk(username, "PLAIN");
                        } else {
                            authFailed();
                        }
                    } catch (IOException e) {
                        events().warn("warn.failed_complete_plain_auth").thrown(e).emit();
                    }
                }

                @Override
                public void failed(Throwable t) {
                    events().warn("warn.plain_auth_check_failed").thrown(t).emit();
                    try {
                        authFailed();
                    } catch (IOException e) {
                        events().warn("warn.failed_send_auth_failure").thrown(e).emit();
                    }
                }
            });
        } catch (IllegalArgumentException e) {
            authFailed();
        }
    }

    private void processLoginUsername(String line) throws IOException {
        try {
            pendingAuthUsername = SaslUtils.decodeBase64ToString(line);
            authState = AuthState.LOGIN_PASSWORD;
            sendContinuation(SaslUtils.encodeBase64("Password:"));
        } catch (IllegalArgumentException e) {
            authFailed();
        }
    }

    private void processLoginPassword(String line) throws IOException {
        try {
            String password = SaslUtils.decodeBase64ToString(line);
            final String username = pendingAuthUsername;

            authenticateUserAsync(username, password, new StorageExecutor.Callback<Boolean>() {
                @Override
                public void completed(Boolean authenticated) {
                    try {
                        if (authenticated) {
                            openMailStoreThenAuthOk(username, "LOGIN");
                        } else {
                            authFailed();
                        }
                    } catch (IOException e) {
                        events().warn("warn.failed_complete_login_auth").thrown(e).emit();
                    }
                }

                @Override
                public void failed(Throwable t) {
                    events().warn("warn.login_auth_check_failed").thrown(t).emit();
                    try {
                        authFailed();
                    } catch (IOException e) {
                        events().warn("warn.failed_send_auth_failure").thrown(e).emit();
                    }
                }
            });
        } catch (IllegalArgumentException e) {
            authFailed();
        }
    }

    private void processScramClientFirst(String line) throws IOException {
        final String clientFirst;
        final String attrString;
        final String username;
        final String clientNonce;
        try {
            clientFirst = SaslUtils.decodeBase64ToString(line);

            if (!clientFirst.startsWith("n,,")) {
                authFailed();
                return;
            }

            attrString = clientFirst.substring(3);
            String usernameParsed = null;
            String clientNonceParsed = null;

            int partStart = 0;
            int attrLen = attrString.length();
            while (partStart <= attrLen) {
                int partEnd = attrString.indexOf(',', partStart);
                if (partEnd < 0) {
                    partEnd = attrLen;
                }
                String part = attrString.substring(partStart, partEnd);
                if (part.startsWith("n=")) {
                    usernameParsed = part.substring(2);
                } else if (part.startsWith("r=")) {
                    clientNonceParsed = part.substring(2);
                }
                partStart = partEnd + 1;
            }

            if (usernameParsed == null || clientNonceParsed == null) {
                authFailed();
                return;
            }
            username = usernameParsed;
            clientNonce = clientNonceParsed;

            if (getRealm() == null) {
                authFailed();
                return;
            }
        } catch (Exception e) {
            authFailed();
            return;
        }

        getScramCredentialsAsync(username, new StorageExecutor.Callback<Realm.ScramCredentials>() {
            @Override
            public void completed(Realm.ScramCredentials found) {
                try {
                    // an unknown user is challenged like any other, and
                    // fails at the proof
                    Realm.ScramCredentials creds = found != null
                            ? found : SaslUtils.placeholderScramCredentials(username);
                    pendingAuthUsername = username;
                    String serverNonce = clientNonce + SaslUtils.generateNonce(16);
                    authNonce = serverNonce;
                    String serverFirst = SaslUtils.generateScramServerFirst(serverNonce,
                            creds.salt, creds.iterations);
                    authChallenge = attrString + "," + serverFirst;
                    authState = AuthState.SCRAM_FINAL;
                    sendContinuation(SaslUtils.encodeBase64(serverFirst));
                } catch (IOException e) {
                    events().warn("warn.failed_complete_scram_client_first").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                try {
                    authFailed();
                } catch (IOException e) {
                    events().warn("warn.failed_send_auth_failure").thrown(e).emit();
                }
            }
        });
    }

    private void processScramClientFinal(String line) throws IOException {
        final String clientFinal;
        try {
            clientFinal = SaslUtils.decodeBase64ToString(line);
            if (getRealm() == null) {
                authFailed();
                return;
            }
        } catch (Exception e) {
            authFailed();
            return;
        }

        // Capture into a local: pendingAuthUsername/pendingAuthTag stay
        // valid until authSucceeded()/authFailed() resets them, which only
        // happens once this callback (or its own failure path) runs, but
        // capturing avoids any doubt about field state at that later point.
        final String username = pendingAuthUsername;
        final String tag = pendingAuthTag;
        getScramCredentialsAsync(username, new StorageExecutor.Callback<Realm.ScramCredentials>() {
            @Override
            public void completed(Realm.ScramCredentials creds) {
                try {
                    if (creds == null) {
                        authFailed();
                        return;
                    }
                    byte[] serverSignature = SaslUtils.verifyScramClientFinal(creds,
                            authChallenge, clientFinal, authNonce);
                    if (serverSignature == null) {
                        authFailed();
                        return;
                    }
                    final byte[] scramServerSignature = serverSignature;
                    openMailStoreAsync(username, "SCRAM-SHA-256",
                            tag, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String serverFinal = "v=" + Base64.getEncoder()
                                        .encodeToString(scramServerSignature);
                                sendContinuation(SaslUtils.encodeBase64(serverFinal));
                                authSucceeded();
                            } catch (IOException e) {
                                events().warn("warn.failed_complete_scram_sha256").thrown(e).emit();
                            }
                        }
                    });
                } catch (IOException e) {
                    events().warn("warn.failed_complete_scram_client_final").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                try {
                    authFailed();
                } catch (IOException e) {
                    events().warn("warn.failed_send_auth_failure").thrown(e).emit();
                }
            }
        });
    }

    private void processOAuthBearerCredentials(String line) throws IOException {
        try {
            String credentials = SaslUtils.decodeBase64ToString(line);
            Map<String, String> params =
                    SaslUtils.parseOAuthBearerCredentials(credentials);

            String user = params.get("user");
            String token = params.get("token");

            if (user == null || token == null) {
                authFailed();
                return;
            }

            final String expectedUser = user;
            getRealm().validateBearerToken(token,
                    awaiting(new StorageExecutor.Callback<Realm.TokenValidationResult>() {
                @Override
                public void completed(Realm.TokenValidationResult result) {
                    try {
                        if (result != null && result.valid
                                && expectedUser.equals(result.username)) {
                            openMailStoreThenAuthOk(expectedUser, "OAUTHBEARER");
                        } else {
                            authFailed();
                        }
                    } catch (IOException e) {
                        events().warn("warn.failed_complete_oauthbearer").thrown(e).emit();
                        authFailedQuietly();
                    }
                }

                @Override
                public void failed(Throwable cause) {
                    events().warn("warn.auth_oauthbearer_error").thrown(cause).emit();
                    authFailedQuietly();
                }
            }));
        } catch (Exception e) {
            authFailed();
        }
    }

    private void authSucceeded() throws IOException {
        sendTaggedOk(pendingAuthTag, "[CAPABILITY "
                + getAdvertisedCapabilities() + "] "
                + L10N.getString("imap.auth_complete"));
        resetAuthState();
    }

    /**
     * Opens the mail store off-loop then sends the SASL AUTHENTICATE OK.
     */
    private void openMailStoreThenAuthOk(String username, String mechanism)
            throws IOException {
        openMailStoreAsync(username, mechanism, pendingAuthTag,
                new Runnable() {
            @Override
            public void run() {
                try {
                    authSucceeded();
                } catch (IOException e) {
                    events().warn("warn.failed_send_auth_ok").thrown(e).emit();
                }
            }
        });
    }

    private void authFailed() throws IOException {
        server.recordAuthFailure(endpoint.getRemoteAddress(), null);
        addSessionEvent("AUTH_FAILED");
        sendTaggedNo(pendingAuthTag, "[AUTHENTICATIONFAILED] "
                + L10N.getString("imap.err.auth_failed"));
        resetAuthState();
        closeIfTooManyFailures();
    }

    private void resetAuthState() {
        authState = AuthState.NONE;
        pendingAuthTag = null;
        pendingAuthUsername = null;
        authChallenge = null;
        authNonce = null;
        if (gssapiExchange != null) {
            gssapiExchange.dispose();
            gssapiExchange = null;
        }
    }

    /**
     * Verifies a username/password with the realm, without waiting for it.
     * The realm, bound to this connection's loop, calls back on that loop
     * when it has answered.
     *
     * @param callback receives the result on the loop thread
     */
    private void authenticateUserAsync(final String username,
            final String password,
            final StorageExecutor.Callback<Boolean> callback) {
        final Realm realm = getRealm();
        if (realm == null) {
            callback.completed(Boolean.FALSE);
            return;
        }
        realm.passwordMatch(username, password, awaiting(callback));
    }

    /**
     * Holds back input while the realm answers, so that a pipelined command
     * cannot race the result, and runs it once the callback has. The realm
     * calls back on this connection's loop without having made the loop
     * wait.
     */
    private <T> RealmCallback<T> awaiting(final StorageExecutor.Callback<T> callback) {
        beginHold();
        return new RealmCallback<T>() {
            @Override
            public void completed(T result) {
                try {
                    callback.completed(result);
                } finally {
                    endHold();
                }
            }

            @Override
            public void failed(Throwable cause) {
                try {
                    callback.failed(cause);
                } finally {
                    endHold();
                }
            }
        };
    }

    /**
     * Asks the realm whether the authenticated user is an administrator and,
     * if so, runs {@code ifAdmin}; otherwise answers the command with a
     * tagged NO carrying {@code deniedKey}. A realm that cannot answer is
     * treated as a refusal.
     */
    private void requireAdmin(final String tag, final String deniedKey,
            final Runnable ifAdmin) {
        Realm realm = getRealm();
        if (realm == null) {
            sendTaggedNoQuietly(tag, deniedKey);
            return;
        }
        realm.isUserInRole(authenticatedUser, "admin",
                awaiting(new StorageExecutor.Callback<Boolean>() {
            @Override
            public void completed(Boolean admin) {
                if (admin != null && admin.booleanValue()) {
                    ifAdmin.run();
                } else {
                    sendTaggedNoQuietly(tag, deniedKey);
                }
            }

            @Override
            public void failed(Throwable cause) {
                events().warn("warn.admin_role_check_failed").thrown(cause).emit();
                sendTaggedNoQuietly(tag, deniedKey);
            }
        }));
    }

    /**
     * Asks the quota manager to load whatever it needs about the user, which
     * for a role-based manager means asking the realm for the user's roles,
     * and then continues. Quota calls made by the session afterwards are
     * plain in-memory lookups.
     */
    private void prepareQuotaThen(String username, final Runnable next) {
        QuotaManager quotaManager = server.getQuotaManager();
        if (quotaManager == null) {
            if (next != null) {
                next.run();
            }
            return;
        }
        quotaManager.prepare(username, endpoint.getSelectorLoop(), new Runnable() {
            @Override
            public void run() {
                if (next != null) {
                    next.run();
                }
            }
        });
    }

    /**
     * Fetches the user's SCRAM credentials from the realm without waiting
     * for it. For {@link org.bluezoo.gumdrop.auth.BasicRealm}, a cache miss
     * runs a 210,000-iteration PBKDF2-HMAC-SHA256 derivation, which the
     * realm moves off the loop itself.
     *
     * @param callback receives the result (or the failure, e.g. an
     *                 {@link UnsupportedOperationException} if this realm
     *                 doesn't support SCRAM) on the loop thread
     */
    private void getScramCredentialsAsync(final String username,
            final StorageExecutor.Callback<Realm.ScramCredentials> callback) {
        final Realm realm = getRealm();
        if (realm == null) {
            callback.completed(null);
            return;
        }
        realm.getScramCredentials(username, awaiting(callback));
    }

    /**
     * Opens the mail store off the SelectorLoop. When a
     * {@link NotAuthenticatedHandler} is configured it is asked to authorise
     * first; {@link AuthenticateState#proceed} (or a custom
     * {@link AuthenticateState#accept}) then completes the open. Otherwise the
     * store is opened directly on {@link StorageExecutor} and
     * {@code onSuccess} runs on the loop thread. On failure a tagged NO is
     * sent and {@code onSuccess} is not run.
     *
     * @param username the authenticated user
     * @param mechanism the SASL mechanism / auth type used
     * @param tag the command tag to reply on
     * @param onSuccess success continuation, run on the loop thread
     */
    private void openMailStoreAsync(final String username,
            final String mechanism, final String tag,
            final Runnable onSuccess) throws IOException {
        authenticatedUser = username;

        if (notAuthenticatedHandler != null) {
            Principal principal = createPrincipal(username);
            String responseTag = (tag != null) ? tag : pendingAuthTag;
            notAuthenticatedHandler.authenticate(
                    new AuthenticateStateImpl(responseTag, mechanism,
                            onSuccess),
                    principal, server.getMailboxFactory());
            return;
        }

        submitOpenMailStore(username, mechanism, tag, onSuccess);
    }

    /**
     * Offloads {@link MailboxFactory#createStore}/{@link MailboxStore#open}
     * to {@link StorageExecutor} and runs {@code onSuccess} on the loop.
     */
    private void submitOpenMailStore(final String username,
            final String mechanism, final String tag,
            final Runnable onSuccess) {
        final MailboxFactory factory = server.getMailboxFactory();
        if (factory == null) {
            state = ImapState.AUTHENTICATED;
            startAuthenticatedSpan(username, mechanism);
            prepareQuotaThen(username, onSuccess);
            return;
        }

        submitStorage(new Callable<MailboxStore>() {
            @Override
            public MailboxStore call() throws IOException {
                MailboxStore s = factory.createStore();
                s.open(username);
                s.addListener(changeListener);
                return s;
            }
        }, new StorageExecutor.Callback<MailboxStore>() {
            @Override
            public void completed(MailboxStore s) {
                if (disconnected) {
                    // The client left while the store was opening; nothing
                    // else will ever close it.
                    closeOffLoop(null, false, s);
                    return;
                }
                if (store != null) {
                    // A second login, pipelined behind this one, finished
                    // opening its own store first.
                    closeOffLoop(null, false, s);
                    sendTaggedNoQuietly(tag, "imap.err.already_authenticated");
                    return;
                }
                store = s;
                metadataFileStore = createMetadataStore(s);
                state = ImapState.AUTHENTICATED;
                startAuthenticatedSpan(username, mechanism);
                prepareQuotaThen(username, onSuccess);
            }

            @Override
            public void failed(Throwable error) {
                events().warn("warn.failed_open_mail_store_for_user")
                        .attr("username", username)
                        .thrown(error).emit();
                recordSessionException(error);
                authenticatedUser = null;
                sendTaggedNoQuietly(tag, "imap.err.internal_error");
            }
        });
    }

    private Principal createPrincipal(final String username) {
        return new Principal() {
            @Override
            public String getName() {
                return username;
            }

            @Override
            public String toString() {
                return "IMAPPrincipal[" + username + "]";
            }
        };
    }

    /**
     * Runs a blocking storage operation off the SelectorLoop thread on the
     * shared {@link StorageExecutor}, delivering the result (or failure) to
     * {@code callback} back on the loop thread. Opening/scanning a mailbox is
     * blocking disk I/O (a full maildir/mbox scan) and must never run on the
     * loop thread, where it would stall every other multiplexed connection.
     *
     * <p>Reads are paused while the operation is in flight so a pipelined
     * command cannot race the result, and resumed before the callback runs.
     *
     * <p>When no pool is available (e.g. a unit-test harness where the server
     * was not started) the operation runs inline to preserve behaviour; in
     * that case reads are neither paused nor resumed.
     *
     * @param op the blocking operation to run off-loop
     * @param callback the continuation, always invoked on the loop thread
     */
    private <T> void submitStorage(final Callable<T> op,
            final StorageExecutor.Callback<T> callback) {
        submitStorage(op, callback, true);
    }

    /**
     * As {@link #submitStorage(Callable, StorageExecutor.Callback)} but with
     * control over read flow. Most commands pause reads while the operation is
     * in flight; APPEND does not, because it must keep reading the client's
     * literal (buffering it) while the target mailbox opens off-loop.
     *
     * @param pauseReads whether to pause reads for the duration of the op
     */
    private <T> void submitStorage(final Callable<T> op,
            final StorageExecutor.Callback<T> callback,
            final boolean pauseReads) {
        SelectorLoop loop = (endpoint != null) ? endpoint.getSelectorLoop() : null;
        Gumdrop gumdrop = (loop != null) ? loop.getGumdrop() : null;
        StorageExecutor exec =
                (gumdrop != null) ? gumdrop.getStorageExecutor() : null;
        if (exec == null) {
            T result;
            try {
                result = op.call();
            } catch (Throwable t) {
                callback.failed(t);
                return;
            }
            callback.completed(result);
            return;
        }

        if (pauseReads) {
            beginHold();
        }
        exec.submit(endpoint, op, new StorageExecutor.Callback<T>() {
            @Override
            public void completed(T result) {
                try {
                    callback.completed(result);
                } finally {
                    if (pauseReads) {
                        endHold();
                    }
                }
            }

            @Override
            public void failed(Throwable error) {
                try {
                    callback.failed(error);
                } finally {
                    if (pauseReads) {
                        endHold();
                    }
                }
            }
        });
    }

    // -- AUTHENTICATED state commands (RFC 9051 section 6.3) --

    // RFC 9051 section 6.3.1 (SELECT) / section 6.3.2 (EXAMINE)
    private void handleSelect(String tag, String args, boolean readOnly)
            throws IOException {
        // Parse mailbox name, then optional (CONDSTORE) / (QRESYNC ...)
        String trimmed = args != null ? args.trim() : "";
        String mailboxName;
        String modifiers = null;

        if (trimmed.startsWith("\"")) {
            int closeQuote = trimmed.indexOf('"', 1);
            if (closeQuote < 0) {
                sendTaggedBad(tag,
                        L10N.getString("imap.err.select_syntax"));
                return;
            }
            mailboxName = trimmed.substring(1, closeQuote);
            String tail = trimmed.substring(closeQuote + 1).trim();
            if (!tail.isEmpty()) {
                modifiers = tail;
            }
        } else {
            int sp = trimmed.indexOf(' ');
            if (sp > 0) {
                String tail = trimmed.substring(sp + 1).trim();
                if (tail.startsWith("(")) {
                    mailboxName = trimmed.substring(0, sp);
                    modifiers = tail;
                } else {
                    mailboxName = trimmed;
                }
            } else {
                mailboxName = trimmed;
            }
        }

        if (mailboxName.isEmpty()) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.select_syntax"));
            return;
        }

        // Parse CONDSTORE / QRESYNC modifiers
        long qresyncUidValidity = -1;
        long qresyncModSeq = -1;
        String qresyncKnownUids = null;

        if (modifiers != null) {
            String upper = modifiers.toUpperCase(Locale.ENGLISH);
            if (upper.startsWith("(CONDSTORE")) {
                condstoreEnabled = true;
            } else if (upper.startsWith("(QRESYNC")) {
                if (!qresyncEnabled) {
                    sendTaggedBad(tag, L10N.getString(
                            "imap.err.qresync_not_enabled"));
                    return;
                }
                condstoreEnabled = true;
                // Parse (QRESYNC (uidvalidity modseq [known-uids]))
                int innerStart = modifiers.indexOf('(', 1);
                int innerEnd = modifiers.lastIndexOf(')');
                if (innerStart > 0 && innerEnd > innerStart) {
                    innerEnd = modifiers.lastIndexOf(')', innerEnd - 1);
                    if (innerEnd < innerStart) {
                        innerEnd = modifiers.length() - 1;
                    }
                    String inner = modifiers.substring(
                            innerStart + 1, innerEnd).trim();
                    String[] parts = Tokens.split(inner);
                    if (parts.length >= 2) {
                        try {
                            qresyncUidValidity =
                                    Long.parseLong(parts[0]);
                            qresyncModSeq =
                                    Long.parseLong(parts[1]);
                        } catch (NumberFormatException e) {
                            sendTaggedBad(tag, L10N.getString(
                                    "imap.err.invalid_arguments"));
                            return;
                        }
                    }
                    if (parts.length >= 3) {
                        qresyncKnownUids = parts[2];
                    }
                }
            }
        }

        SelectStateImpl selectState = new SelectStateImpl(tag, mailboxName,
                readOnly, qresyncUidValidity, qresyncModSeq,
                qresyncKnownUids);

        if (state == ImapState.SELECTED && selectedHandler != null) {
            if (readOnly) {
                selectedHandler.examine(selectState, store, mailboxName);
            } else {
                selectedHandler.select(selectState, store, mailboxName);
            }
            return;
        }

        if (authenticatedHandler != null) {
            if (readOnly) {
                authenticatedHandler.examine(selectState, store, mailboxName);
            } else {
                authenticatedHandler.select(selectState, store, mailboxName);
            }
            return;
        }

        executeSelect(tag, mailboxName, readOnly, qresyncUidValidity,
                qresyncModSeq, qresyncKnownUids);
    }

    private void executeSelect(final String tag, final String mailboxName,
            final boolean readOnly, final long qresyncUidValidity,
            final long qresyncModSeq, final String qresyncKnownUids) {
        // Closing the previously selected mailbox and opening the new one are
        // blocking disk operations (a full maildir/mbox scan); offload them to
        // the storage pool. The response below reads only in-memory state that
        // the scan populated, so it runs on the loop thread in the callback.
        final Mailbox previous = selectedMailbox;
        final boolean previousReadOnly = selectedReadOnly;
        final MailboxStore currentStore = store;
        selectedMailbox = null;
        selectedMailboxName = null;
        // what was waiting is in the mailbox about to be opened
        pendingChanges.clear();

        submitStorage(new Callable<Mailbox>() {
            @Override
            public Mailbox call() throws IOException {
                if (previous != null) {
                    previous.close(!previousReadOnly);
                }
                return currentStore.openMailbox(mailboxName, readOnly);
            }
        }, new StorageExecutor.Callback<Mailbox>() {
            @Override
            public void completed(Mailbox mbox) {
                if (disconnected) {
                    // The client left while the mailbox was opening.
                    closeOffLoop(mbox, false, null);
                    return;
                }
                if (selectedMailbox != null) {
                    // Another SELECT, pipelined behind this one, completed
                    // first; this one replaces it.
                    closeOffLoop(selectedMailbox, !selectedReadOnly, null);
                }
                try {
                    selectedMailbox = mbox;
                    selectedMailboxName = mailboxName;
                    selectedReadOnly = readOnly;
                    state = ImapState.SELECTED;

                    addSessionAttribute("imap.mailbox", mailboxName);
                    addSessionAttribute("imap.mailbox.readonly", readOnly);
                    addSessionEvent(readOnly ? "EXAMINE" : "SELECT");

                    int count = selectedMailbox.getMessageCount();
                    lastReportedExists = count;
                    lastReportedUIDs = snapshotUIDs(selectedMailbox, count);
                    sendUntagged(count + " EXISTS");
                    sendUntagged("0 RECENT");
                    sendUntagged("FLAGS ("
                            + formatFlags(selectedMailbox.getPermanentFlags())
                            + ")");
                    sendUntagged("OK [PERMANENTFLAGS ("
                            + formatFlags(selectedMailbox.getPermanentFlags())
                            + ")]");
                    sendUntagged("OK [UIDVALIDITY "
                            + selectedMailbox.getUidValidity() + "]");
                    sendUntagged("OK [UIDNEXT "
                            + selectedMailbox.getUidNext() + "]");

                    // RFC 8474: MAILBOXID response code
                    if (server.isEnableOBJECTID()) {
                        String mailboxId = selectedMailbox.getMailboxId();
                        if (mailboxId != null) {
                            sendUntagged("OK [MAILBOXID (" + mailboxId + ")]");
                        }
                    }

                    if (condstoreEnabled) {
                        long highestModSeq =
                                selectedMailbox.getHighestModSeq();
                        if (highestModSeq > 0) {
                            sendUntagged("OK [HIGHESTMODSEQ "
                                    + highestModSeq + "]");
                        }
                    }

                    if (qresyncUidValidity >= 0 && qresyncModSeq >= 0
                            && selectedMailbox.getUidValidity()
                                    == qresyncUidValidity) {
                        sendQresyncData(qresyncModSeq, qresyncKnownUids);
                    }

                    String accessMode =
                            readOnly ? "[READ-ONLY]" : "[READ-WRITE]";
                    sendTaggedOk(tag, accessMode + " "
                            + L10N.getString("imap.select_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_complete_select_for")
                            .attr("mailbox_name", mailboxName)
                            .thrown(e).emit();
                    recordSessionException(e);
                    sendTaggedNoQuietly(tag, "imap.err.mailbox_not_found");
                }
            }

            @Override
            public void failed(Throwable error) {
                if (isExpectedMissingMailbox(error)) {
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.log(Level.FINE, MessageFormat.format(
                                L10N.getString("warn.failed_open_mailbox"), mailboxName), error);
                    }
                } else {
                    JulWarnings.warn(LOGGER, MessageFormat.format(
                            L10N.getString("warn.failed_open_mailbox"), mailboxName), error);
                }
                recordSessionException(error);
                sendTaggedNoQuietly(tag, "imap.err.mailbox_not_found");
            }
        });
    }

    private static boolean isExpectedMissingMailbox(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof IOException) {
                String msg = t.getMessage();
                if (msg != null && msg.startsWith("Mailbox does not exist:")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Sends a tagged NO with the message for {@code messageKey}, swallowing any
     * I/O error raised while writing the reply. Used from storage-offload
     * callbacks, whose {@code failed} continuation cannot propagate a checked
     * {@link IOException}.
     */
    private void sendTaggedNoQuietly(String tag, String messageKey) {
        try {
            sendTaggedNo(tag, L10N.getString(messageKey));
        } catch (IOException e) {
            events().warn("warn.failed_send_tagged_no").thrown(e).emit();
        }
    }

    /**
     * As {@link #sendTaggedNoQuietly(String, String)} but with a response-code
     * prefix such as {@code "[TRYCREATE] "}.
     */
    private void sendTaggedNoQuietly(String tag, String prefix,
            String messageKey) {
        try {
            sendTaggedNo(tag, prefix + L10N.getString(messageKey));
        } catch (IOException e) {
            events().warn("warn.failed_send_tagged_no").thrown(e).emit();
        }
    }

    /**
     * Sends QRESYNC resynchronization data after SELECT:
     * VANISHED (EARLIER) for expunged UIDs and FETCH for modified
     * messages since the given modSeq.
     */
    private void sendQresyncData(long sinceModSeq,
            String knownUids) throws IOException {
        // Send VANISHED (EARLIER) for expunged UIDs
        List<Long> expunged =
                selectedMailbox.getExpungedSince(sinceModSeq);
        // Filter to known UID range if the client provided one
        if (knownUids != null && !knownUids.isEmpty()
                && !expunged.isEmpty()) {
            try {
                MessageSet uidSet = MessageSet.parse(knownUids);
                long max = selectedMailbox.getUidNext() - 1;
                List<Long> filtered = new ArrayList<Long>();
                for (int i = 0; i < expunged.size(); i++) {
                    Long uid = expunged.get(i);
                    if (uidSet.contains(uid, max)) {
                        filtered.add(uid);
                    }
                }
                expunged = filtered;
            } catch (IllegalArgumentException ignored) {
                // Malformed UID set; report all expunged
            }
        }
        if (!expunged.isEmpty()) {
            StringBuilder sb = new StringBuilder("VANISHED (EARLIER) ");
            for (int i = 0; i < expunged.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(expunged.get(i));
            }
            sendUntagged(sb.toString());
        }

        // Send FETCH for messages changed since modSeq
        List<Long> changed =
                selectedMailbox.getChangedSince(sinceModSeq);
        if (!changed.isEmpty()) {
            Set<Long> changedSet = new HashSet<Long>(changed);
            int count = selectedMailbox.getMessageCount();
            for (int msgNum = 1; msgNum <= count; msgNum++) {
                long uid = resolveUid(selectedMailbox, msgNum);
                if (changedSet.contains(uid)) {
                    Set<Flag> flags =
                            selectedMailbox.getFlags(msgNum);
                    long modSeq =
                            selectedMailbox.getModSeq(msgNum);
                    sendUntagged(msgNum + " FETCH (UID " + uid
                            + " FLAGS (" + formatFlags(flags)
                            + ") MODSEQ (" + modSeq + "))");
                }
            }
        }
    }

    // RFC 9051 section 6.3.3 - CREATE command
    private void handleCreate(String tag, String args) throws IOException {
        String mailboxName = parseMailboxName(args);
        if (mailboxName == null) {
            sendTaggedBad(tag, L10N.getString("imap.err.create_syntax"));
            return;
        }

        CreateStateImpl createState = new CreateStateImpl(tag, mailboxName);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.create(createState, store, mailboxName);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.create(createState, store, mailboxName);
            return;
        }

        executeCreate(tag, mailboxName);
    }

    private void executeCreate(final String tag, final String mailboxName) {
        final MailboxStore currentStore = store;
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() throws IOException {
                currentStore.createMailbox(mailboxName);
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void ignored) {
                try {
                    sendTaggedOk(tag, L10N.getString("imap.create_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_create_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                sendTaggedNoQuietly(tag, "imap.err.create_failed");
            }
        });
    }

    // RFC 9051 section 6.3.4 - DELETE command
    private void handleDelete(String tag, String args) throws IOException {
        String mailboxName = parseMailboxName(args);
        if (mailboxName == null) {
            sendTaggedBad(tag, L10N.getString("imap.err.delete_syntax"));
            return;
        }

        DeleteStateImpl deleteState = new DeleteStateImpl(tag, mailboxName);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.delete(deleteState, store, mailboxName);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.delete(deleteState, store, mailboxName);
            return;
        }

        executeDelete(tag, mailboxName);
    }

    private void executeDelete(final String tag, final String mailboxName) {
        final MailboxStore currentStore = store;
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() throws IOException {
                currentStore.deleteMailbox(mailboxName);
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void ignored) {
                try {
                    metadataSupport.onMailboxDeleted(mailboxName);
                    sendTaggedOk(tag, L10N.getString("imap.delete_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_delete_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                sendTaggedNoQuietly(tag, "imap.err.delete_failed");
            }
        });
    }

    // RFC 9051 section 6.3.5 - RENAME command
    private void handleRename(String tag, String args) throws IOException {
        String[] parts = parseQuotedStrings(args, 2);
        if (parts == null || parts.length < 2) {
            sendTaggedBad(tag, L10N.getString("imap.err.rename_syntax"));
            return;
        }

        RenameStateImpl renameState =
                new RenameStateImpl(tag, parts[0], parts[1]);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.rename(renameState, store, parts[0], parts[1]);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.rename(renameState, store, parts[0],
                    parts[1]);
            return;
        }

        executeRename(tag, parts[0], parts[1]);
    }

    private void executeRename(final String tag, final String oldName,
            final String newName) {
        final MailboxStore currentStore = store;
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() throws IOException {
                currentStore.renameMailbox(oldName, newName);
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void ignored) {
                try {
                    metadataSupport.onMailboxRenamed(oldName, newName);
                    sendTaggedOk(tag, L10N.getString("imap.rename_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_rename_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                sendTaggedNoQuietly(tag, "imap.err.rename_failed");
            }
        });
    }

    // RFC 9051 section 6.3.6 - SUBSCRIBE command
    private void handleSubscribe(String tag, String args) throws IOException {
        String mailboxName = parseMailboxName(args);
        if (mailboxName == null) {
            sendTaggedBad(tag, L10N.getString("imap.err.subscribe_syntax"));
            return;
        }

        SubscribeStateImpl subState =
                new SubscribeStateImpl(tag, mailboxName, false);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.subscribe(subState, store, mailboxName);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.subscribe(subState, store, mailboxName);
            return;
        }

        executeSubscribe(tag, mailboxName, false);
    }

    // RFC 9051 section 6.3.7 - UNSUBSCRIBE command
    private void handleUnsubscribe(String tag, String args) throws IOException {
        String mailboxName = parseMailboxName(args);
        if (mailboxName == null) {
            sendTaggedBad(tag, L10N.getString("imap.err.unsubscribe_syntax"));
            return;
        }

        SubscribeStateImpl subState =
                new SubscribeStateImpl(tag, mailboxName, true);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.unsubscribe(subState, store, mailboxName);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.unsubscribe(subState, store, mailboxName);
            return;
        }

        executeSubscribe(tag, mailboxName, true);
    }

    private void executeSubscribe(final String tag, final String mailboxName,
            final boolean unsubscribe) {
        final MailboxStore currentStore = store;
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() throws IOException {
                if (unsubscribe) {
                    currentStore.unsubscribe(mailboxName);
                } else {
                    currentStore.subscribe(mailboxName);
                }
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void ignored) {
                try {
                    String key = unsubscribe
                            ? "imap.unsubscribe_complete"
                            : "imap.subscribe_complete";
                    sendTaggedOk(tag, L10N.getString(key));
                } catch (IOException e) {
                    events().warn("warn.failed_send_subscribe_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                sendTaggedNoQuietly(tag, unsubscribe
                        ? "imap.err.unsubscribe_failed"
                        : "imap.err.subscribe_failed");
            }
        });
    }

    // RFC 9051 section 6.3.8 - LIST command
    private void handleList(String tag, String args) throws IOException {
        String[] parts = parseQuotedStrings(args, 2);
        if (parts == null || parts.length < 2) {
            sendTaggedBad(tag, L10N.getString("imap.err.list_syntax"));
            return;
        }

        String reference = parts[0];
        String pattern = parts[1];

        ListStateImpl listState =
                new ListStateImpl(tag, false, reference, pattern);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.list(listState, store, reference, pattern);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.list(listState, store, reference, pattern);
            return;
        }

        executeList(tag, reference, pattern, false);
    }

    // RFC 9051 section 6.3.9 - LSUB command (deprecated, backward compat)
    private void handleLsub(String tag, String args) throws IOException {
        String[] parts = parseQuotedStrings(args, 2);
        if (parts == null || parts.length < 2) {
            sendTaggedBad(tag, L10N.getString("imap.err.lsub_syntax"));
            return;
        }

        ListStateImpl listState =
                new ListStateImpl(tag, true, parts[0], parts[1]);
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.lsub(listState, store, parts[0], parts[1]);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.lsub(listState, store, parts[0], parts[1]);
            return;
        }

        executeList(tag, parts[0], parts[1], true);
    }

    private void executeList(final String tag, final String reference,
            final String pattern, final boolean lsub) {
        final MailboxStore currentStore = store;
        submitStorage(new Callable<List<String[]>>() {
            @Override
            public List<String[]> call() throws IOException {
                List<String> mailboxes = lsub
                        ? currentStore.listSubscribed(reference, pattern)
                        : currentStore.listMailboxes(reference, pattern);
                String delim = String.valueOf(
                        currentStore.getHierarchyDelimiter());
                List<String[]> entries = new ArrayList<String[]>(
                        mailboxes.size());
                for (String name : mailboxes) {
                    Set<MailboxAttribute> attrs =
                            currentStore.getMailboxAttributes(name);
                    StringBuilder attrStr = new StringBuilder();
                    for (MailboxAttribute attr : attrs) {
                        if (attrStr.length() > 0) {
                            attrStr.append(' ');
                        }
                        attrStr.append(attr.getImapAtom());
                    }
                    entries.add(new String[] {
                            attrStr.toString(), delim, name });
                }
                return entries;
            }
        }, new StorageExecutor.Callback<List<String[]>>() {
            @Override
            public void completed(List<String[]> entries) {
                try {
                    String cmd = lsub ? "LSUB" : "LIST";
                    for (String[] entry : entries) {
                        sendUntagged(cmd + " (" + entry[0] + ") \""
                                + entry[1] + "\" "
                                + quoteMailboxName(entry[2]));
                    }
                    String key = lsub ? "imap.lsub_complete"
                            : "imap.list_complete";
                    sendTaggedOk(tag, L10N.getString(key));
                } catch (IOException e) {
                    events().warn("warn.failed_send_list_lsub_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                sendTaggedNoQuietly(tag, lsub
                        ? "imap.err.lsub_failed"
                        : "imap.err.list_failed");
            }
        });
    }

    // RFC 2342 - NAMESPACE command
    private void handleNamespace(String tag) throws IOException {
        if (!server.isEnableNAMESPACE()) {
            sendTaggedBad(tag, L10N.getString("imap.err.unknown_command"));
            return;
        }

        char delim = store.getHierarchyDelimiter();

        // RFC 2342: personal namespace (always present)
        String personal = "((\"" + store.getPersonalNamespace()
                + "\" \"" + delim + "\"))";

        // RFC 2342: other users' namespace (second element)
        String otherUsers;
        String otherUsersNs = store.getOtherUsersNamespace();
        if (otherUsersNs != null) {
            otherUsers = "((\"" + otherUsersNs + "\" \"" + delim + "\"))";
        } else {
            otherUsers = "NIL";
        }

        // RFC 2342: shared namespace (third element)
        String shared;
        String sharedNs = store.getSharedNamespace();
        if (sharedNs != null) {
            shared = "((\"" + sharedNs + "\" \"" + delim + "\"))";
        } else {
            shared = "NIL";
        }

        sendUntagged("NAMESPACE " + personal + " " + otherUsers
                + " " + shared);
        sendTaggedOk(tag, L10N.getString("imap.namespace_complete"));
    }

    // RFC 9051 section 6.3.11 - STATUS command
    private void handleStatus(String tag, String args) throws IOException {
        int parenStart = args.indexOf('(');
        if (parenStart < 0) {
            sendTaggedBad(tag, L10N.getString("imap.err.status_syntax"));
            return;
        }

        String mailboxName = parseMailboxName(
                args.substring(0, parenStart).trim());
        String attrsStr = args.substring(parenStart + 1,
                args.lastIndexOf(')'));
        List<String> attrList = new ArrayList<String>();
        StringTokenizer attrTokenizer = new StringTokenizer(attrsStr);
        while (attrTokenizer.hasMoreTokens()) {
            attrList.add(attrTokenizer.nextToken());
        }
        String[] attrs = attrList.toArray(new String[0]);

        if (state == ImapState.SELECTED && selectedHandler != null) {
            Set<StatusItem> statusItems = parseStatusItems(attrs);
            selectedHandler.status(
                    new SelectedStatusStateImpl(tag, mailboxName, attrs),
                    store, mailboxName, statusItems);
            return;
        }
        if (authenticatedHandler != null) {
            Set<StatusItem> statusItems = parseStatusItems(attrs);
            authenticatedHandler.status(
                    new AuthenticatedStatusStateImpl(tag, mailboxName, attrs),
                    store, mailboxName, statusItems);
            return;
        }

        executeStatus(tag, mailboxName, attrs);
    }

    private Set<StatusItem> parseStatusItems(String[] attrs) {
        Set<StatusItem> items = EnumSet.noneOf(StatusItem.class);
        for (String attr : attrs) {
            StatusItem item = StatusItem.fromImapName(attr);
            if (item != null) {
                items.add(item);
            }
        }
        return items;
    }

    private void executeStatus(String tag, String mailboxName, String[] attrs)
            throws IOException {
        // Opening the mailbox is a blocking scan; the per-attribute reads and
        // the closing write are blocking too. Run the whole response build off
        // the loop and only send the finished string back on the loop thread.
        final MailboxStore currentStore = store;
        final String mbxName = mailboxName;
        final String[] statusAttrs = attrs;
        final String quotedName = quoteMailboxName(mailboxName);
        final Mailbox inUse = isSelectedMailbox(mailboxName) ? selectedMailbox : null;

        submitStorage(new Callable<String>() {
            @Override
            public String call() throws IOException {
                Mailbox mailbox = (inUse != null) ? inUse
                        : currentStore.openMailbox(mbxName, true);
                try {
                    StringBuilder response = new StringBuilder();
                    response.append("STATUS ");
                    response.append(quotedName);
                    response.append(" (");

                    boolean first = true;
                    for (String attr : statusAttrs) {
                        if (!first) {
                            response.append(' ');
                        }
                        first = false;

                        String upper = attr.toUpperCase(Locale.ROOT);
                        switch (upper) {
                            case "MESSAGES":
                                int msgCount = mailbox.getMessageCount();
                                response.append("MESSAGES ");
                                response.append(msgCount);
                                break;
                            case "UIDNEXT":
                                long uidNext = mailbox.getUidNext();
                                response.append("UIDNEXT ");
                                response.append(uidNext);
                                break;
                            case "UIDVALIDITY":
                                long uidValidity = mailbox.getUidValidity();
                                response.append("UIDVALIDITY ");
                                response.append(uidValidity);
                                break;
                            case "UNSEEN":
                                int unseen = 0;
                                int total = mailbox.getMessageCount();
                                for (int n = 1; n <= total; n++) {
                                    Set<Flag> seen = mailbox.getFlags(n);
                                    if (seen == null || !seen.contains(Flag.SEEN)) {
                                        unseen++;
                                    }
                                }
                                response.append("UNSEEN ");
                                response.append(unseen);
                                break;
                            case "RECENT":
                                // Not tracked, as in the 0 RECENT of SELECT
                                response.append("RECENT 0");
                                break;
                            case "SIZE":
                                long size = mailbox.getMailboxSize();
                                response.append("SIZE ");
                                response.append(size);
                                break;
                            case "HIGHESTMODSEQ":
                                long hms = mailbox.getHighestModSeq();
                                response.append("HIGHESTMODSEQ ");
                                response.append(hms);
                                break;
                            case "MAILBOXID":
                                // RFC 8474
                                String mailboxId = mailbox.getMailboxId();
                                if (mailboxId != null) {
                                    response.append("MAILBOXID (");
                                    response.append(mailboxId);
                                    response.append(')');
                                }
                                break;
                            default:
                                break;
                        }
                    }
                    response.append(')');
                    return response.toString();
                } finally {
                    if (inUse == null) {
                        mailbox.close(false);
                    }
                }
            }
        }, new StorageExecutor.Callback<String>() {
            @Override
            public void completed(String statusResponse) {
                try {
                    sendUntagged(statusResponse);
                    sendTaggedOk(tag,
                            L10N.getString("imap.status_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_status_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                LOGGER.log(Level.FINE, MessageFormat.format(L10N.getString("debug.status_failed"), mbxName), error);
                try {
                    sendTaggedNo(tag,
                            L10N.getString("imap.err.status_failed"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_status_error").thrown(e).emit();
                }
            }
        });
    }

    // RFC 9051 section 6.3.12 - APPEND command
    private void handleAppend(String tag, String args) throws IOException {
        if (store == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }

        String remaining = args.trim();

        String mailboxName;
        if (remaining.startsWith("\"")) {
            int endQuote = remaining.indexOf('"', 1);
            if (endQuote < 0) {
                sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
                return;
            }
            mailboxName = remaining.substring(1, endQuote);
            remaining = remaining.substring(endQuote + 1).trim();
        } else {
            int spaceIdx = remaining.indexOf(' ');
            if (spaceIdx < 0) {
                sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
                return;
            }
            mailboxName = remaining.substring(0, spaceIdx);
            remaining = remaining.substring(spaceIdx + 1).trim();
        }

        Set<Flag> flags = null;
        if (remaining.startsWith("(")) {
            int endParen = remaining.indexOf(')');
            if (endParen < 0) {
                sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
                return;
            }
            String flagStr = remaining.substring(1, endParen);
            flags = EnumSet.noneOf(Flag.class);
            StringTokenizer flagTokenizer = new StringTokenizer(flagStr);
            while (flagTokenizer.hasMoreTokens()) {
                String f = flagTokenizer.nextToken();
                if (!f.isEmpty()) {
                    Flag flag = Flag.fromImapAtom(f);
                    if (flag != null) {
                        flags.add(flag);
                    }
                }
            }
            remaining = remaining.substring(endParen + 1).trim();
        }

        OffsetDateTime internalDate = null;
        if (remaining.startsWith("\"")) {
            int endQuote = remaining.indexOf('"', 1);
            if (endQuote < 0) {
                sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
                return;
            }
            String dateStr = remaining.substring(1, endQuote);
            try {
                internalDate = parseInternalDate(dateStr);
            } catch (Exception e) {
                LOGGER.log(Level.FINE, MessageFormat.format(L10N.getString("debug.invalid_internal_date"), dateStr), e);
            }
            remaining = remaining.substring(endQuote + 1).trim();
        }

        if (!remaining.startsWith("{") || !remaining.endsWith("}")) {
            sendTaggedBad(tag, L10N.getString("imap.err.literal_expected"));
            return;
        }

        String literalSpec = remaining.substring(1, remaining.length() - 1);
        boolean nonSync = literalSpec.endsWith("+");
        if (nonSync) {
            literalSpec = literalSpec.substring(0, literalSpec.length() - 1);
        }

        long literalSize;
        try {
            literalSize = Long.parseLong(literalSpec);
        } catch (NumberFormatException e) {
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_literal_size"));
            return;
        }

        if (literalSize < 0 || literalSize > server.getMaxLiteralSize()) {
            sendTaggedNo(tag, L10N.getString("imap.err.literal_too_large"));
            closeIfLiteralAlreadySent(nonSync);
            return;
        }

        QuotaManager quotaManager = server.getQuotaManager();
        if (quotaManager != null) {
            if (!quotaManager.canStore(authenticatedUser, literalSize)) {
                Quota quota = quotaManager.getQuota(authenticatedUser);
                sendTaggedNo(tag, "[OVERQUOTA] "
                        + MessageFormat.format(
                                L10N.getString("imap.err.quota_exceeded"),
                                QuotaPolicy.formatSize(literalSize),
                                QuotaPolicy.formatSize(
                                        quota.getStorageRemaining())));
                return;
            }
        }

        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.append(
                    new AppendStateImpl(tag, literalSize, nonSync,
                            mailboxName, flags, internalDate),
                    store, mailboxName, flags, internalDate);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.append(
                    new AppendStateImpl(tag, literalSize, nonSync,
                            mailboxName, flags, internalDate),
                    store, mailboxName, flags, internalDate);
            return;
        }

        executeAppendDirect(tag, mailboxName, flags, internalDate,
                literalSize, nonSync);
    }

    private void executeAppendDirect(String tag, String mailboxName,
            Set<Flag> flags, OffsetDateTime internalDate,
            long literalSize, boolean nonSync) throws IOException {
        // Opening the target mailbox / async append writer is blocking disk
        // I/O and must not run on the loop. Literal bytes arriving while the
        // open is in flight are buffered and flushed on completion; reads are
        // NOT paused so pipelined LITERAL+ data is never stranded.
        appendTag = tag;
        appendLiteralRemaining = literalSize;
        appendMailboxName = mailboxName;
        appendMessageSize = literalSize;
        appendMailbox = null;
        appendWriter = null;
        appendFlags = flags;
        appendInternalDate = internalDate;
        appendMailboxOpening = true;
        appendDiscarding = false;
        appendPendingData = new ByteArrayOutputStream();

        addSessionEvent("APPEND_START");
        addSessionAttribute("imap.append.mailbox", mailboxName);
        addSessionAttribute("imap.append.size", literalSize);

        if (!nonSync) {
            sendContinuation(L10N.getString("imap.ready_for_literal"));
        }
        // Tell the lexer to deliver the literal's octets via rawBytes()
        // instead of tokenising them as more command syntax. This must
        // happen synchronously here (not deferred to a check after
        // dispatchCommand() returns, the way SMTP's DATA/BDAT transition
        // works) because appendLiteralRemaining can also be set later,
        // asynchronously, from AppendStateImpl.readyForData() when an
        // application-provided SelectedHandler/AuthenticatedHandler defers
        // its append() decision - see the matching call there.
        lexer.enterLiteral(literalSize);

        final String mbxName = mailboxName;
        final Set<Flag> appendFlagsCopy = flags;
        final OffsetDateTime date = internalDate;
        final MailboxStore currentStore = store;
        final Mailbox borrowed = (!selectedReadOnly && isSelectedMailbox(mbxName))
                ? selectedMailbox : null;

        submitStorage(new Callable<AppendOpenResult>() {
            @Override
            public AppendOpenResult call() throws IOException {
                Mailbox m = (borrowed != null) ? borrowed
                        : currentStore.openMailbox(mbxName, false);
                try {
                    return new AppendOpenResult(m,
                            m.openAsyncAppend(appendFlagsCopy, date));
                } catch (IOException | RuntimeException e) {
                    if (borrowed == null) {
                        m.close(false);
                    }
                    throw e;
                }
            }
        }, new StorageExecutor.Callback<AppendOpenResult>() {
            @Override
            public void completed(final AppendOpenResult opened) {
                if (disconnected) {
                    // The client left while the mailbox was opening.
                    submitStorage(new Callable<Void>() {
                        @Override
                        public Void call() {
                            abandon(opened.writer, opened.mailbox);
                            return null;
                        }
                    }, ignoringResult(), false);
                    return;
                }
                appendMailbox = opened.mailbox;
                appendOpened = opened.mailbox;
                appendMailboxOpening = false;
                appendWriter = opened.writer;
                if (appendLiteralRemaining == 0) {
                    // Literal already fully buffered - write + finish
                    // off-loop in finishAppend (no AFC race on the loop).
                    finishAppend();
                    return;
                }
                flushPendingAppendDataToWriter();
            }

            @Override
            public void failed(Throwable error) {
                events().warn("warn.failed_start_append")
                        .attr("mailbox_name", mbxName)
                        .thrown(error).emit();
                recordSessionException(error);
                appendMailbox = null;
                appendWriter = null;
                appendMailboxOpening = false;
                appendPendingData = null;
                if (appendLiteralRemaining > 0) {
                    appendDiscarding = true;
                } else {
                    sendAppendFailure();
                    resetAppendState();
                }
            }
        }, false);
    }

    private static final class AppendOpenResult {
        final Mailbox mailbox;
        final AsyncMessageWriter writer;
        AppendOpenResult(Mailbox mailbox, AsyncMessageWriter writer) {
            this.mailbox = mailbox;
            this.writer = writer;
        }
    }

    /**
     * Flushes literal bytes buffered while the async append writer was opening.
     * Writes are asynchronous (AFC); does not block the SelectorLoop.
     */
    private void flushPendingAppendDataToWriter() {
        if (appendPendingData == null || appendWriter == null) {
            appendPendingData = null;
            return;
        }
        byte[] data = appendPendingData.toByteArray();
        appendPendingData = null;
        if (data.length == 0) {
            return;
        }
        final ByteBuffer copy = ByteBuffer.wrap(data);
        appendWriter.write(copy, new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer result, ByteBuffer attachment) {
                // Flushed
            }

            @Override
            public void failed(Throwable exc, ByteBuffer attachment) {
                events().warn("warn.async_append_flush_write_failed").thrown(exc).emit();
                endpoint.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (appendLiteralRemaining > 0) {
                            appendDiscarding = true;
                        } else {
                            sendAppendFailure();
                            resetAppendState();
                        }
                    }
                });
            }
        });
    }

    /**
     * Finalises a completed APPEND. Maildir finish (Files.move) and mbox
     * FileChannel writes run on StorageExecutor - never on the loop.
     */
    private void finishAppend() {
        final String tag = appendTag;
        final long messageSize = appendMessageSize;
        final Mailbox mb = appendMailbox;
        final AsyncMessageWriter writer = appendWriter;
        final byte[] bufferedData = (appendPendingData != null)
                ? appendPendingData.toByteArray() : new byte[0];
        final AppendDataHandler dataHandler = appendDataHandler;

        // Clear wire state before offloading so a late literal cannot race.
        appendDataHandler = null;
        appendTag = null;
        appendPendingData = null;
        appendWriter = null;
        appendMailbox = null;
        appendOpened = null;
        appendMailboxOpening = false;
        appendDiscarding = false;
        appendFlags = null;
        appendInternalDate = null;
        appendMailboxName = null;
        appendMessageSize = 0;

        if (dataHandler != null) {
            // An application AppendDataHandler owns completion of the
            // message (AppendDataHandler.appendComplete).
            dataHandler.appendComplete(new AppendCompleteStateImpl(tag), mb);
            return;
        }

        if (mb == null || writer == null) {
            // the open failed, or never gave a writer (an append owned by an
            // application handler has returned above)
            try {
                sendTaggedNo(tag, "[TRYCREATE] "
                        + L10N.getString("imap.err.append_failed"));
            } catch (IOException e) {
                events().warn("warn.failed_send_append_error").thrown(e).emit();
            }
            if (mb != null) {
                submitStorage(new Callable<Void>() {
                    @Override
                    public Void call() {
                        abandon(null, mb);
                        return null;
                    }
                }, ignoringResult(), false);
            }
            return;
        }

        long uidValidity = 0;
        try {
            uidValidity = mb.getUidValidity();
        } catch (IOException e) {
            uidValidity = 0;
        }
        final long expectedUidValidity = uidValidity;

        // writer.write() is genuinely asynchronous (backed by
        // AsynchronousFileChannel under Maildir, completed on the JDK's
        // own async I/O threads, not ours) - chain off its own
        // completion handler here on the loop thread rather than
        // blocking a StorageExecutor thread waiting on a different
        // thread pool to finish work it isn't doing. Only the actual
        // blocking file I/O in finish()/mb.close() is submitted to
        // StorageExecutor, matching this method's doc comment.
        finishAppendViaWriter(tag, messageSize, mb, writer, bufferedData,
                expectedUidValidity);
    }

    /**
     * Finalises an APPEND that used the streaming {@link AsyncMessageWriter}.
     * Flushes any final buffered bytes via the writer's own async write()
     * (no blocking wait - see {@link #finishAppend}), then, once that
     * completes, submits the writer's finish() and mb.close() to
     * StorageExecutor since those do real blocking file I/O.
     */
    private void finishAppendViaWriter(final String tag,
            final long messageSize, final Mailbox mb,
            final AsyncMessageWriter writer, final byte[] bufferedData,
            final long expectedUidValidity) {
        CompletionHandler<Integer, ByteBuffer> onFlushed =
                new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer result, ByteBuffer attachment) {
                submitStorage(new Callable<Long>() {
                    @Override
                    public Long call() throws Exception {
                        try {
                            long uid = finishAsyncWriter(writer);
                            closeAppendTarget(mb);
                            return Long.valueOf(uid);
                        } catch (Exception e) {
                            try {
                                writer.abort();
                            } catch (Exception ignored) {
                                // Best-effort cleanup
                            }
                            try {
                                closeAppendTarget(mb);
                            } catch (IOException ce) {
                                LOGGER.log(Level.FINE,
                                        L10N.getString("debug.error_closing_append_mailbox"), ce);
                            }
                            throw e;
                        }
                    }
                }, appendCompletionCallback(tag, messageSize,
                        expectedUidValidity));
            }

            @Override
            public void failed(final Throwable exc, ByteBuffer attachment) {
                // write()'s completion handler may run on the async I/O
                // implementation's own thread, not the loop thread; marshal
                // back before touching session/session-response state.
                endpoint.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            writer.abort();
                        } catch (Exception ignored) {
                            // Best-effort cleanup
                        }
                        try {
                            closeAppendTarget(mb);
                        } catch (IOException ce) {
                            LOGGER.log(Level.FINE,
                                    L10N.getString("debug.error_closing_append_mailbox"), ce);
                        }
                        appendCompletionCallback(tag, messageSize,
                                expectedUidValidity).failed(exc);
                    }
                });
            }
        };

        if (bufferedData.length > 0) {
            writer.write(ByteBuffer.wrap(bufferedData), onFlushed);
        } else {
            onFlushed.completed(0, ByteBuffer.wrap(bufferedData));
        }
    }

    /**
     * Builds the shared tagged-response callback for a completed or failed
     * APPEND, used by both the buffered-fallback path in
     * {@link #finishAppend} and the streaming-writer path in
     * {@link #finishAppendViaWriter}.
     */
    private StorageExecutor.Callback<Long> appendCompletionCallback(
            final String tag, final long messageSize,
            final long expectedUidValidity) {
        return new StorageExecutor.Callback<Long>() {
            @Override
            public void completed(Long uid) {
                QuotaManager quotaManager = server.getQuotaManager();
                if (quotaManager != null) {
                    quotaManager.recordMessageAdded(authenticatedUser,
                            messageSize);
                }
                addSessionEvent("APPEND_COMPLETE");
                addSessionAttribute("imap.append.uid", uid);
                try {
                    sendTaggedOk(tag, "[APPENDUID "
                            + expectedUidValidity + " " + uid + "] "
                            + L10N.getString("imap.append_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_append_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                events().warn("warn.failed_complete_append").thrown(error).emit();
                addSessionEvent("APPEND_FAILED");
                recordSessionException(error);
                Throwable cause = (error instanceof IOException)
                        ? error.getCause() : error;
                String msg = (cause instanceof HeaderLineTooLongException)
                    ? L10N.getString("imap.err.header_line_too_long")
                    : (cause instanceof HeaderValueTooLongException)
                        ? L10N.getString("imap.err.header_value_too_long")
                        : L10N.getString("imap.err.append_failed");
                try {
                    sendTaggedNo(tag, msg);
                } catch (IOException e2) {
                    events().warn("warn.failed_send_append_error").thrown(e2).emit();
                }
            }
        };
    }

    private static long finishAsyncWriter(AsyncMessageWriter writer)
            throws Exception {
        final AtomicReference<Long> uidRef = new AtomicReference<Long>();
        final AtomicReference<Throwable> errRef =
                new AtomicReference<Throwable>();
        final CountDownLatch latch = new CountDownLatch(1);
        writer.finish(new CompletionHandler<Long, Void>() {
            @Override
            public void completed(Long uid, Void att) {
                uidRef.set(uid);
                latch.countDown();
            }

            @Override
            public void failed(Throwable exc, Void att) {
                errRef.set(exc);
                latch.countDown();
            }
        });
        if (!latch.await(STORAGE_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IOException(L10N.getString("imap.err.append_failed"));
        }
        if (errRef.get() != null) {
            Throwable t = errRef.get();
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new IOException(t);
        }
        Long uid = uidRef.get();
        return uid != null ? uid.longValue() : 0L;
    }

    /**
     * Gives up the APPEND in progress: aborts its writer and closes the
     * mailbox this handler opened for it, off the loop. Does nothing once
     * {@link #finishAppend()} has taken them over, or a second time.
     */
    private void abandonAppend() {
        final AsyncMessageWriter writer = appendWriter;
        final Mailbox opened = appendOpened;
        appendWriter = null;
        appendOpened = null;
        if (writer == null && opened == null) {
            return;
        }
        submitStorage(new Callable<Void>() {
            @Override
            public Void call() {
                abandon(writer, opened);
                return null;
            }
        }, ignoringResult(), false);
    }

    /**
     * Sends the tagged NO for a failed APPEND (mailbox could not be opened or
     * written), swallowing any I/O error while writing the reply.
     */
    private void sendAppendFailure() {
        abandonAppend();
        try {
            sendTaggedNo(appendTag, "[TRYCREATE] "
                    + L10N.getString("imap.err.append_failed"));
        } catch (IOException e) {
            events().warn("warn.failed_send_append_error").thrown(e).emit();
        }
    }

    private void resetAppendState() {
        abandonAppend();
        appendDataHandler = null;
        appendTag = null;
        appendMailbox = null;
        appendMailboxName = null;
        appendMessageSize = 0;
        appendMailboxOpening = false;
        appendDiscarding = false;
        appendPendingData = null;
        appendFlags = null;
        appendInternalDate = null;
    }

    // RFC 9051 section 6.3.12: IMAP date-time format
    // "dd-Mon-yyyy HH:mm:ss +/-hhmm" e.g. "14-Jul-2023 02:44:18 +0200"
    private static final DateTimeFormatter IMAP_DATE_TIME =
            new DateTimeFormatterBuilder()
                    .parseCaseInsensitive()
                    .optionalStart().appendLiteral(' ').optionalEnd()
                    .appendValue(ChronoField.DAY_OF_MONTH, 1, 2,
                            SignStyle.NOT_NEGATIVE)
                    .appendLiteral('-')
                    .appendText(ChronoField.MONTH_OF_YEAR,
                            TextStyle.SHORT)
                    .appendLiteral('-')
                    .appendValue(ChronoField.YEAR, 4)
                    .appendLiteral(' ')
                    .appendValue(ChronoField.HOUR_OF_DAY, 2)
                    .appendLiteral(':')
                    .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
                    .appendLiteral(':')
                    .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
                    .appendLiteral(' ')
                    .appendOffset("+HHmm", "+0000")
                    .toFormatter(Locale.US);

    private OffsetDateTime parseInternalDate(String dateStr) {
        if (dateStr == null) {
            return OffsetDateTime.now();
        }
        return OffsetDateTime.parse(dateStr.trim(), IMAP_DATE_TIME);
    }

    // RFC 5161 / RFC 7162 - ENABLE command
    private void handleEnable(String tag, String args)
            throws IOException {
        if (args == null || args.trim().isEmpty()) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        StringBuilder enabled = new StringBuilder();
        StringTokenizer st = new StringTokenizer(args);
        while (st.hasMoreTokens()) {
            String ext = st.nextToken().toUpperCase(Locale.ENGLISH);
            if (ext.equals("CONDSTORE")
                    && server.isEnableCONDSTORE()
                    && !condstoreEnabled) {
                condstoreEnabled = true;
                if (enabled.length() > 0) {
                    enabled.append(' ');
                }
                enabled.append("CONDSTORE");
            } else if (ext.equals("QRESYNC")
                    && server.isEnableQRESYNC()
                    && !qresyncEnabled) {
                qresyncEnabled = true;
                condstoreEnabled = true; // QRESYNC implies CONDSTORE
                if (enabled.length() > 0) {
                    enabled.append(' ');
                }
                enabled.append("QRESYNC");
            } else if (ext.equals("UTF8=ACCEPT")
                    && server.isEnableUTF8ACCEPT()
                    && !utf8AcceptEnabled) {
                utf8AcceptEnabled = true;
                if (enabled.length() > 0) {
                    enabled.append(' ');
                }
                enabled.append("UTF8=ACCEPT");
            } else if (ext.equals("NOTIFY")
                    && server.isEnableNOTIFY()
                    && !notifyEnabled) {
                notifyEnabled = true;
                notifySupport.handleEnableNotify();
                if (enabled.length() > 0) {
                    enabled.append(' ');
                }
                enabled.append("NOTIFY");
            }
        }
        if (enabled.length() > 0) {
            sendUntagged("ENABLED " + enabled);
        }
        sendTaggedOk(tag, L10N.getString("imap.enable_complete"));
    }

    // RFC 2177 - IDLE command (push notifications)
    private void handleIdle(String tag) throws IOException {
        if (!server.isEnableIDLE()) {
            sendTaggedBad(tag, L10N.getString("imap.err.unknown_command"));
            return;
        }

        idling = true;
        idleTag = tag;
        sendContinuation(L10N.getString("imap.idle_waiting"));
        // from here each change is told as it arrives
        reportMailboxChanges(null);
    }

    private void handleIdleDone() throws IOException {
        idling = false;
        sendTaggedOk(idleTag, L10N.getString("imap.idle_complete"));
        idleTag = null;
    }

    // -- QUOTA commands (RFC 9208) --

    // RFC 9208 section 3.1 - GETQUOTA command
    private void handleGetQuota(String tag, String args) throws IOException {
        if (!server.isEnableQUOTA()) {
            sendTaggedBad(tag, L10N.getString("imap.err.quota_not_supported"));
            return;
        }

        QuotaManager quotaManager = server.getQuotaManager();
        if (quotaManager == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.quota_not_configured"));
            return;
        }

        String quotaRoot = parseQuotaRoot(args);
        String targetUser = extractUserFromQuotaRoot(quotaRoot);
        if (targetUser == null) {
            targetUser = authenticatedUser;
        }

        final String quotaTarget = targetUser;
        final String root = quotaRoot;
        final QuotaManager manager = quotaManager;
        Runnable proceed = new Runnable() {
            @Override
            public void run() {
                try {
                    getQuotaAuthorized(tag, root, quotaTarget, manager);
                } catch (IOException e) {
                    events().warn("warn.failed_send_quota").thrown(e).emit();
                }
            }
        };
        if (targetUser.equals(authenticatedUser)) {
            proceed.run();
        } else {
            requireAdmin(tag, "imap.err.quota_access_denied", proceed);
        }
    }

    /** GETQUOTA once the user is allowed to see {@code targetUser}'s quota. */
    private void getQuotaAuthorized(String tag, String quotaRoot,
            String targetUser, QuotaManager quotaManager) throws IOException {
        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.getQuota(
                    new QuotaStateImpl(tag, QuotaStateImpl.Command.GET_QUOTA,
                            quotaRoot, targetUser),
                    quotaManager, store, quotaRoot);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.getQuota(
                    new QuotaStateImpl(tag, QuotaStateImpl.Command.GET_QUOTA,
                            quotaRoot, targetUser),
                    quotaManager, store, quotaRoot);
            return;
        }

        Quota quota = quotaManager.getQuota(targetUser);
        sendQuotaResponse(quotaRoot, quota);

        sendTaggedOk(tag, L10N.getString("imap.quota_complete"));
    }

    // RFC 9208 section 3.2 - GETQUOTAROOT command
    private void handleGetQuotaRoot(String tag, String args) throws IOException {
        if (!server.isEnableQUOTA()) {
            sendTaggedBad(tag, L10N.getString("imap.err.quota_not_supported"));
            return;
        }

        QuotaManager quotaManager = server.getQuotaManager();
        if (quotaManager == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.quota_not_configured"));
            return;
        }

        String mailboxName = parseMailboxName(args);
        if (mailboxName == null || mailboxName.isEmpty()) {
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.getQuotaRoot(
                    new QuotaStateImpl(tag,
                            QuotaStateImpl.Command.GET_QUOTA_ROOT,
                            mailboxName, authenticatedUser),
                    quotaManager, store, mailboxName);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.getQuotaRoot(
                    new QuotaStateImpl(tag,
                            QuotaStateImpl.Command.GET_QUOTA_ROOT,
                            mailboxName, authenticatedUser),
                    quotaManager, store, mailboxName);
            return;
        }

        String quotaRoot = "";
        String quotedMailbox = quoteString(mailboxName);
        String quotedRoot = quoteString(quotaRoot);
        sendUntagged("QUOTAROOT " + quotedMailbox + " " + quotedRoot);

        Quota quota = quotaManager.getQuota(authenticatedUser);
        sendQuotaResponse(quotaRoot, quota);

        sendTaggedOk(tag, L10N.getString("imap.quotaroot_complete"));
    }

    // RFC 9208 section 3.3 - SETQUOTA command
    private void handleSetQuota(String tag, String args) throws IOException {
        if (!server.isEnableQUOTA()) {
            sendTaggedBad(tag, L10N.getString("imap.err.quota_not_supported"));
            return;
        }

        QuotaManager quotaManager = server.getQuotaManager();
        if (quotaManager == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.quota_not_configured"));
            return;
        }

        final String setArgs = args;
        final QuotaManager manager = quotaManager;
        requireAdmin(tag, "imap.err.quota_permission_denied", new Runnable() {
            @Override
            public void run() {
                try {
                    setQuotaAuthorized(tag, setArgs, manager);
                } catch (IOException e) {
                    events().warn("warn.failed_send_quota").thrown(e).emit();
                }
            }
        });
    }

    /** SETQUOTA once the user is known to be an administrator. */
    private void setQuotaAuthorized(String tag, String args,
            QuotaManager quotaManager) throws IOException {
        int parenStart = args.indexOf('(');
        if (parenStart < 0) {
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String quotaRoot = parseQuotaRoot(args.substring(0, parenStart).trim());
        String targetUser = extractUserFromQuotaRoot(quotaRoot);
        if (targetUser == null) {
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_quota_root"));
            return;
        }

        String resourceList = args.substring(parenStart + 1);
        int parenEnd = resourceList.lastIndexOf(')');
        if (parenEnd >= 0) {
            resourceList = resourceList.substring(0, parenEnd);
        }

        long storageLimit = -1;
        long messageLimit = -1;

        StringTokenizer st = new StringTokenizer(resourceList);
        while (st.hasMoreTokens()) {
            String resourceName = st.nextToken().toUpperCase(Locale.ROOT);
            if (!st.hasMoreTokens()) {
                sendTaggedBad(tag,
                        L10N.getString("imap.err.invalid_arguments"));
                return;
            }
            String limitStr = st.nextToken();

            try {
                long limit = Long.parseLong(limitStr);
                if ("STORAGE".equals(resourceName)) {
                    storageLimit = limit * 1024;
                } else if ("MESSAGE".equals(resourceName)) {
                    messageLimit = limit;
                }
            } catch (NumberFormatException e) {
                sendTaggedBad(tag,
                        L10N.getString("imap.err.invalid_arguments"));
                return;
            }
        }

        Map<String, Long> resourceLimits = new LinkedHashMap<String, Long>();
        if (storageLimit >= 0) {
            Long storageLimitValue = Long.valueOf(storageLimit);
            resourceLimits.put("STORAGE", storageLimitValue);
        }
        if (messageLimit >= 0) {
            Long messageLimitValue = Long.valueOf(messageLimit);
            resourceLimits.put("MESSAGE", messageLimitValue);
        }

        if (state == ImapState.SELECTED && selectedHandler != null) {
            selectedHandler.setQuota(
                    new QuotaStateImpl(tag,
                            QuotaStateImpl.Command.SET_QUOTA,
                            quotaRoot, targetUser, storageLimit,
                            messageLimit),
                    quotaManager, store, quotaRoot, resourceLimits);
            return;
        }
        if (authenticatedHandler != null) {
            authenticatedHandler.setQuota(
                    new QuotaStateImpl(tag,
                            QuotaStateImpl.Command.SET_QUOTA,
                            quotaRoot, targetUser, storageLimit,
                            messageLimit),
                    quotaManager, store, quotaRoot, resourceLimits);
            return;
        }

        quotaManager.setUserQuota(targetUser, storageLimit, messageLimit);

        Quota quota = quotaManager.getQuota(targetUser);
        sendQuotaResponse(quotaRoot, quota);

        sendTaggedOk(tag, L10N.getString("imap.setquota_complete"));
    }

    private void sendQuotaResponse(String quotaRoot, Quota quota)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("QUOTA ").append(quoteString(quotaRoot)).append(" (");

        if (!quota.isStorageUnlimited()) {
            sb.append("STORAGE ").append(quota.getStorageUsedKB());
            sb.append(" ").append(quota.getStorageLimitKB());
        }

        if (!quota.isMessageUnlimited()) {
            if (!quota.isStorageUnlimited()) {
                sb.append(" ");
            }
            sb.append("MESSAGE ").append(quota.getMessageCount());
            sb.append(" ").append(quota.getMessageLimit());
        }

        sb.append(")");
        sendUntagged(sb.toString());
    }

    private String parseQuotaRoot(String args) {
        if (args == null) {
            return "";
        }
        args = args.trim();
        if (args.startsWith("\"")) {
            int endQuote = args.indexOf('"', 1);
            if (endQuote > 0) {
                return args.substring(1, endQuote);
            }
        }
        return args;
    }

    private String extractUserFromQuotaRoot(String quotaRoot) {
        if (quotaRoot == null || quotaRoot.isEmpty()) {
            return authenticatedUser;
        }
        if (quotaRoot.startsWith("user.")) {
            return quotaRoot.substring(5);
        }
        return quotaRoot;
    }

    private String quoteString(String s) {
        if (s == null || s.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '(' || c == ')' || c == '{' || c == '"'
                    || c == '\\' || c < 32) {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    // -- SELECTED state commands (RFC 9051 section 6.4) --

    // RFC 9051 section 6.4.1 - CLOSE command
    private void handleClose(String tag) throws IOException {
        if (selectedHandler != null) {
            selectedHandler.close(new CloseStateImpl(tag, true),
                    selectedMailbox);
            return;
        }

        executeClose(tag, true);
    }

    // RFC 9051 section 6.4.2 - UNSELECT command
    private void handleUnselect(String tag) throws IOException {
        if (selectedHandler != null) {
            selectedHandler.unselect(new CloseStateImpl(tag, false),
                    selectedMailbox);
            return;
        }

        executeClose(tag, false);
    }

    private void executeClose(final String tag, final boolean expunge) {
        final Mailbox mbox = selectedMailbox;
        final boolean doExpunge = expunge && !selectedReadOnly;
        selectedMailbox = null;
        selectedMailboxName = null;
        selectedReadOnly = false;
        lastReportedExists = -1;
        lastReportedUIDs = null;
        state = ImapState.AUTHENTICATED;

        if (mbox == null) {
            try {
                String key = expunge ? "imap.close_complete"
                        : "imap.unselect_complete";
                sendTaggedOk(tag, L10N.getString(key));
            } catch (IOException e) {
                events().warn("warn.failed_send_close_unselect_ok").thrown(e).emit();
            }
            return;
        }

        submitStorage(new Callable<Void>() {
            @Override
            public Void call() throws IOException {
                mbox.close(doExpunge);
                return null;
            }
        }, new StorageExecutor.Callback<Void>() {
            @Override
            public void completed(Void ignored) {
                try {
                    String key = expunge ? "imap.close_complete"
                            : "imap.unselect_complete";
                    sendTaggedOk(tag, L10N.getString(key));
                } catch (IOException e) {
                    events().warn("warn.failed_send_close_unselect_ok").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof MailboxInUseException) {
                    // another session holds removal: the mailbox is closed
                    // and the messages stay marked for a later expunge
                    completed(null);
                    return;
                }
                events().warn("warn.failed_close_mailbox").thrown(error).emit();
                recordSessionException(error);
                sendTaggedNoQuietly(tag, "imap.err.internal_error");
            }
        });
    }

    // RFC 9051 section 6.4.3 - EXPUNGE command
    private void handleExpunge(String tag) throws IOException {
        if (selectedReadOnly) {
            sendTaggedNo(tag, L10N.getString("imap.err.read_only"));
            return;
        }

        if (selectedHandler != null) {
            selectedHandler.expunge(new ExpungeStateImpl(tag, null),
                    selectedMailbox);
            return;
        }

        executeExpunge(tag, null);
    }

    // RFC 4315 / RFC 9051 section 6.4.9 - UID EXPUNGE command
    private void handleUidExpunge(String tag, String args)
            throws IOException {
        if (selectedReadOnly) {
            sendTaggedNo(tag, L10N.getString("imap.err.read_only"));
            return;
        }

        MessageSet uidSet;
        try {
            uidSet = MessageSet.parse(args.trim());
        } catch (IllegalArgumentException e) {
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (selectedHandler != null) {
            selectedHandler.uidExpunge(new ExpungeStateImpl(tag, uidSet),
                    selectedMailbox, uidSet);
            return;
        }

        executeExpunge(tag, uidSet);
    }

    /**
     * True when the message is marked deleted, either by the IMAP
     * {@code \Deleted} flag or by the in-memory deletion mark.
     */
    private boolean isMarkedDeleted(Mailbox mbox, int msgNum)
            throws IOException {
        return mbox.isDeleted(msgNum)
                || mbox.getFlags(msgNum).contains(Flag.DELETED);
    }

    /**
     * Expunges messages marked deleted: every such message when
     * {@code uidSet} is null, otherwise only those whose UID is in the set
     * (UID EXPUNGE).
     */
    private void executeExpunge(final String tag, final MessageSet uidSet) {
        final Mailbox mbox = selectedMailbox;
        final boolean useQresync = qresyncEnabled;

        submitStorage(new Callable<Object>() {
            @Override
            public Object call() throws IOException {
                // null: every deleted message; otherwise only the deleted
                // messages whose UID is in the UID EXPUNGE set.
                Set<Integer> targets = null;
                if (uidSet != null) {
                    targets = new HashSet<Integer>();
                    List<Integer> listed =
                            resolveMatchingMessages(mbox, uidSet, true);
                    for (int i = 0; i < listed.size(); i++) {
                        int msgNum = listed.get(i).intValue();
                        if (isMarkedDeleted(mbox, msgNum)) {
                            targets.add(Integer.valueOf(msgNum));
                        }
                    }
                }
                List<Long> expungedUids = new ArrayList<Long>();
                if (useQresync) {
                    int count = mbox.getMessageCount();
                    for (int msgNum = 1; msgNum <= count; msgNum++) {
                        boolean selected = (targets != null)
                                ? targets.contains(Integer.valueOf(msgNum))
                                : isMarkedDeleted(mbox, msgNum);
                        if (selected) {
                            expungedUids.add(Long.valueOf(mbox.getUid(msgNum)));
                        }
                    }
                }
                List<Integer> expunged;
                if (targets == null) {
                    expunged = mbox.expunge();
                } else if (targets.isEmpty()) {
                    expunged = new ArrayList<Integer>();
                } else {
                    List<Integer> toExpunge = new ArrayList<Integer>(targets);
                    expunged = mbox.expungeMessages(toExpunge);
                }
                if (useQresync) {
                    return expungedUids;
                }
                return expunged;
            }
        }, new StorageExecutor.Callback<Object>() {
            @Override
            // Unchecked: the Callable above returns a List<Long> exactly
            // when useQresync is true (checked below), so this generic
            // erasure cast is safe by construction, not statically provable.
            @SuppressWarnings("unchecked")
            public void completed(Object result) {
                try {
                    if (useQresync) {
                        List<Long> expungedUids = (List<Long>) result;
                        if (!expungedUids.isEmpty()) {
                            StringBuilder sb =
                                    new StringBuilder("VANISHED ");
                            for (int i = 0; i < expungedUids.size(); i++) {
                                if (i > 0) {
                                    sb.append(',');
                                }
                                sb.append(expungedUids.get(i));
                            }
                            sendUntagged(sb.toString());
                        }
                    } else {
                        // The numbers are pre-expunge sequence numbers in
                        // ascending order; each EXPUNGE renumbers the
                        // messages after it (RFC 9051 section 7.5.1), so
                        // report them highest first.
                        List<Integer> expunged = (List<Integer>) result;
                        for (int i = expunged.size() - 1; i >= 0; i--) {
                            sendUntagged(expunged.get(i) + " EXPUNGE");
                        }
                    }
                    sendTaggedOk(tag,
                            L10N.getString("imap.expunge_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_expunge_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof MailboxInUseException) {
                    try {
                        sendTaggedNo(tag, "[INUSE] " + L10N.getString("imap.err.expunge_failed"));
                    } catch (IOException e) {
                        events().warn("warn.failed_send_expunge_response").thrown(e).emit();
                    }
                } else {
                    sendTaggedNoQuietly(tag, "imap.err.expunge_failed");
                }
            }
        });
    }

    // RFC 9051 section 6.4.4 - SEARCH command
    private void handleSearch(String tag, String args, boolean uid)
            throws IOException {
        if (selectedMailbox == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }
        if (args.trim().isEmpty()) {
            // RFC 3501/5256: a search program is required
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (selectedHandler != null) {
            try {
                SearchParser parser = new SearchParser(args);
                SearchCriteria criteria = parser.parse();
                SearchStateImpl searchState = new SearchStateImpl(tag, uid);
                searchState.setCriteria(criteria);
                if (uid) {
                    selectedHandler.uidSearch(searchState,
                            selectedMailbox, criteria);
                } else {
                    selectedHandler.search(searchState,
                            selectedMailbox, criteria);
                }
                return;
            } catch (ParseException e) {
                sendTaggedBad(tag, MessageFormat.format(
                        L10N.getString("imap.err.search_syntax"),
                        e.getMessage()));
                return;
            }
        }

        executeSearch(tag, args, uid);
    }

    private void executeSearch(String tag, String args, boolean uid)
            throws IOException {
        try {
            SearchParser parser = new SearchParser(args);
            SearchCriteria criteria = parser.parse();
            executeSearchWithCriteria(tag, criteria, uid);
        } catch (ParseException e) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.search_syntax"), e.getMessage()));
        } catch (UnsupportedOperationException e) {
            sendTaggedNo(tag, L10N.getString("imap.err.search_not_supported"));
        }
    }

    private void executeSearchWithCriteria(String tag,
            SearchCriteria criteria, boolean uid) throws IOException {
        // The mailbox scan performed by search() is blocking disk I/O; offload
        // it. Formatting the result set below reads only in-memory UID/MODSEQ
        // maps, so it runs on the loop thread in the callback.
        final Mailbox mbox = selectedMailbox;
        final SearchCriteria crit = criteria;
        final boolean uidMode = uid;

        submitStorage(new Callable<List<Integer>>() {
            @Override
            public List<Integer> call() throws IOException {
                return mbox.search(crit);
            }
        }, new StorageExecutor.Callback<List<Integer>>() {
            @Override
            public void completed(List<Integer> results) {
                try {
                    StringBuilder response = new StringBuilder("SEARCH");
                    long highestModSeq = 0;
                    for (Integer msgNum : results) {
                        if (uidMode) {
                            long uidStr = mbox.getUid(msgNum);
                            response.append(' ');
                            response.append(uidStr);
                        } else {
                            response.append(' ');
                            response.append(msgNum);
                        }
                        if (condstoreEnabled) {
                            long ms = mbox.getModSeq(msgNum);
                            if (ms > highestModSeq) {
                                highestModSeq = ms;
                            }
                        }
                    }

                    // RFC 7162: include MODSEQ in SEARCH response
                    if (condstoreEnabled && highestModSeq > 0
                            && !results.isEmpty()) {
                        response.append(" (MODSEQ ");
                        response.append(highestModSeq);
                        response.append(')');
                    }

                    String searchResponse = response.toString();
                    sendUntagged(searchResponse);
                    sendTaggedOk(tag,
                            L10N.getString("imap.search_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_search_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof UnsupportedOperationException) {
                    sendTaggedNoQuietly(tag,
                            "imap.err.search_not_supported");
                } else {
                    events().warn("warn.search_failed").thrown(error).emit();
                    recordSessionException(error);
                    sendTaggedNoQuietly(tag, "imap.err.internal_error");
                }
            }
        });
    }

    // RFC 5256 - SORT and UID SORT
    private void handleSort(String tag, String args, boolean uid)
            throws IOException {
        if (!server.isEnableSORT()) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.unknown_command"), "SORT"));
            return;
        }
        if (selectedMailbox == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }
        if (args.trim().isEmpty()) {
            // RFC 3501/5256: a search program is required
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        try {
            SortRequest request = new SortParser(args).parse();
            if (!ImapCharset.isSortThreadSupported(request.getCharset())) {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.sort_charset"));
                return;
            }
            executeSort(tag, request, uid);
        } catch (ParseException e) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.sort_syntax"), e.getMessage()));
        }
    }

    private void executeSort(String tag, SortRequest request, boolean uid)
            throws IOException {
        final Mailbox mbox = selectedMailbox;
        final SearchCriteria crit = request.getSearchCriteria();
        final List<SortCriterion> program = request.getSortProgram();
        final boolean uidMode = uid;

        submitStorage(new Callable<List<Integer>>() {
            @Override
            public List<Integer> call() throws IOException {
                List<Integer> results = new ArrayList<>(mbox.search(crit));
                MessageSorter.sort(mbox, results, program);
                return results;
            }
        }, new StorageExecutor.Callback<List<Integer>>() {
            @Override
            public void completed(List<Integer> results) {
                try {
                    StringBuilder response = new StringBuilder("SORT");
                    for (Integer msgNum : results) {
                        response.append(' ');
                        if (uidMode) {
                            response.append(mbox.getUid(msgNum));
                        } else {
                            response.append(msgNum);
                        }
                    }
                    sendUntagged(response.toString());
                    sendTaggedOk(tag,
                            L10N.getString("imap.sort_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_sort_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof UnsupportedOperationException) {
                    sendTaggedNoQuietly(tag, "imap.err.search_not_supported");
                } else {
                    events().warn("warn.sort_failed").thrown(error).emit();
                    recordSessionException(error);
                    sendTaggedNoQuietly(tag, "imap.err.internal_error");
                }
            }
        });
    }

    // RFC 5256 - THREAD and UID THREAD
    private void handleThread(String tag, String args, boolean uid)
            throws IOException {
        if (!server.isEnableSORT()) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.unknown_command"), "THREAD"));
            return;
        }
        if (selectedMailbox == null) {
            sendTaggedNo(tag, L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }
        if (args.trim().isEmpty()) {
            // RFC 3501/5256: a search program is required
            sendTaggedBad(tag, L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        try {
            ThreadRequest request = new ThreadParser(args).parse();
            if (!ImapCharset.isSortThreadSupported(request.getCharset())) {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.thread_charset"));
                return;
            }
            executeThread(tag, request, uid);
        } catch (ParseException e) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.thread_syntax"), e.getMessage()));
        }
    }

    private void executeThread(String tag, ThreadRequest request, boolean uid)
            throws IOException {
        final Mailbox mbox = selectedMailbox;
        final SearchCriteria crit = request.getSearchCriteria();
        final ThreadAlgorithm algorithm = request.getAlgorithm();
        final boolean uidMode = uid;

        submitStorage(new Callable<String>() {
            @Override
            public String call() throws IOException {
                List<Integer> results = new ArrayList<>(mbox.search(crit));
                return MessageThreader.thread(mbox, results, algorithm,
                        uidMode);
            }
        }, new StorageExecutor.Callback<String>() {
            @Override
            public void completed(String threadData) {
                try {
                    StringBuilder response = new StringBuilder("THREAD");
                    if (threadData != null && !threadData.isEmpty()) {
                        response.append(' ');
                        response.append(threadData);
                    }
                    sendUntagged(response.toString());
                    sendTaggedOk(tag,
                            L10N.getString("imap.thread_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_thread_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof UnsupportedOperationException) {
                    sendTaggedNoQuietly(tag, "imap.err.search_not_supported");
                } else {
                    events().warn("warn.thread_failed").thrown(error).emit();
                    recordSessionException(error);
                    sendTaggedNoQuietly(tag, "imap.err.internal_error");
                }
            }
        });
    }

    // RFC 9051 section 6.4.9 - UID command prefix
    private void handleUid(String tag, String args) throws IOException {
        int spaceIndex = args.indexOf(' ');
        if (spaceIndex <= 0) {
            sendTaggedBad(tag, L10N.getString("imap.err.uid_syntax"));
            return;
        }

        String command = args.substring(0, spaceIndex).toUpperCase();
        String subArgs = args.substring(spaceIndex + 1);

        switch (command) {
            case "FETCH":
                handleFetch(tag, subArgs, true);
                break;
            case "SEARCH":
                handleSearch(tag, subArgs, true);
                break;
            case "SORT":
                handleSort(tag, subArgs, true);
                break;
            case "THREAD":
                handleThread(tag, subArgs, true);
                break;
            case "STORE":
                handleStore(tag, subArgs, true);
                break;
            case "COPY":
                handleCopy(tag, subArgs, true);
                break;
            case "MOVE":
                handleMove(tag, subArgs, true);
                break;
            case "EXPUNGE":
                handleUidExpunge(tag, subArgs);
                break;
            default:
                sendTaggedBad(tag, MessageFormat.format(
                        L10N.getString("imap.err.unknown_command"),
                        "UID " + command));
        }
    }

    // RFC 9051 section 6.4.5 - FETCH command
    private void handleFetch(String tag, String args, boolean uid)
            throws IOException {
        if (selectedMailbox == null) {
            sendTaggedNo(tag,
                    L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }

        int spaceIdx = args.indexOf(' ');
        if (spaceIdx <= 0) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String seqSetStr = args.substring(0, spaceIdx);
        String itemsStr = args.substring(spaceIdx + 1).trim();

        MessageSet seqSet;
        try {
            seqSet = MessageSet.parse(seqSetStr);
        } catch (IllegalArgumentException e) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        Set<String> fetchItems = parseFetchItems(itemsStr);
        if (fetchItems == null || fetchItems.isEmpty()) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        // RFC 7162: requesting MODSEQ implicitly enables CONDSTORE
        if (containsFetchItem(fetchItems, "MODSEQ")) {
            condstoreEnabled = true;
        }

        if (selectedHandler != null) {
            FetchStateImpl state =
                    new FetchStateImpl(tag, seqSet, fetchItems, uid);
            if (uid) {
                selectedHandler.uidFetch(state, selectedMailbox,
                        seqSet, fetchItems);
            } else {
                selectedHandler.fetch(state, selectedMailbox,
                        seqSet, fetchItems);
            }
            return;
        }

        executeFetch(tag, selectedMailbox, seqSet, fetchItems, uid);
    }

    // RFC 9051 section 6.4.6 - STORE command
    private void handleStore(String tag, String args, boolean uid)
            throws IOException {
        if (selectedMailbox == null) {
            sendTaggedNo(tag,
                    L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }

        if (selectedReadOnly) {
            sendTaggedNo(tag, L10N.getString("imap.err.read_only"));
            return;
        }

        int spaceIdx = args.indexOf(' ');
        if (spaceIdx <= 0) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String seqSetStr = args.substring(0, spaceIdx);
        String rest = args.substring(spaceIdx + 1).trim();

        MessageSet seqSet;
        try {
            seqSet = MessageSet.parse(seqSetStr);
        } catch (IllegalArgumentException e) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        // CONDSTORE: parse optional (UNCHANGEDSINCE modseq)
        long unchangedSince = -1;
        if (rest.startsWith("(")) {
            int closeParen = rest.indexOf(')');
            if (closeParen > 0) {
                String modifier = rest.substring(1, closeParen)
                        .trim().toUpperCase(Locale.ENGLISH);
                if (modifier.startsWith("UNCHANGEDSINCE ")) {
                    try {
                        unchangedSince = Long.parseLong(
                                modifier.substring(15).trim());
                    } catch (NumberFormatException e) {
                        sendTaggedBad(tag, L10N.getString(
                                "imap.err.invalid_arguments"));
                        return;
                    }
                    // Implicitly enable CONDSTORE per RFC 7162
                    condstoreEnabled = true;
                }
                rest = rest.substring(closeParen + 1).trim();
            }
        }

        spaceIdx = rest.indexOf(' ');
        if (spaceIdx <= 0) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String actionStr = rest.substring(0, spaceIdx);
        String flagsStr = rest.substring(spaceIdx + 1).trim();

        boolean silent = actionStr.toUpperCase(Locale.ENGLISH)
                .endsWith(".SILENT");
        StoreAction action = StoreAction.fromImapKeyword(actionStr);
        if (action == null) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        Set<Flag> flags = parseFlagList(flagsStr);
        if (flags == null) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (selectedHandler != null) {
            StoreStateImpl storeState = new StoreStateImpl(tag, seqSet,
                    action, flags, silent, uid, unchangedSince);
            if (uid) {
                selectedHandler.uidStore(storeState, selectedMailbox,
                        seqSet, action, flags, silent);
            } else {
                selectedHandler.store(storeState, selectedMailbox,
                        seqSet, action, flags, silent);
            }
            return;
        }

        executeStore(tag, selectedMailbox, seqSet, action, flags,
                silent, uid, unchangedSince);
    }

    // RFC 9051 section 6.4.7 - COPY command
    private void handleCopy(String tag, String args, boolean uid)
            throws IOException {
        if (selectedMailbox == null) {
            sendTaggedNo(tag,
                    L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }

        int spaceIdx = args.indexOf(' ');
        if (spaceIdx <= 0) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String seqSetStr = args.substring(0, spaceIdx);
        String mailboxName = parseMailboxName(
                args.substring(spaceIdx + 1).trim());

        if (mailboxName == null || mailboxName.isEmpty()) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        MessageSet seqSet;
        try {
            seqSet = MessageSet.parse(seqSetStr);
        } catch (IllegalArgumentException e) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (selectedHandler != null) {
            CopyStateImpl copyState =
                    new CopyStateImpl(tag, seqSet, mailboxName, uid);
            if (uid) {
                selectedHandler.uidCopy(copyState, store, selectedMailbox,
                        seqSet, mailboxName);
            } else {
                selectedHandler.copy(copyState, store, selectedMailbox,
                        seqSet, mailboxName);
            }
            return;
        }

        executeCopy(tag, selectedMailbox, seqSet, mailboxName, uid);
    }

    // RFC 6851 - MOVE command
    private void handleMove(String tag, String args, boolean uid)
            throws IOException {
        if (!server.isEnableMOVE()) {
            sendTaggedBad(tag, MessageFormat.format(
                    L10N.getString("imap.err.unknown_command"), "MOVE"));
            return;
        }

        if (selectedMailbox == null) {
            sendTaggedNo(tag,
                    L10N.getString("imap.err.no_mailbox_selected"));
            return;
        }

        if (selectedReadOnly) {
            sendTaggedNo(tag, L10N.getString("imap.err.read_only"));
            return;
        }

        int spaceIdx = args.indexOf(' ');
        if (spaceIdx <= 0) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        String seqSetStr = args.substring(0, spaceIdx);
        String mailboxName = parseMailboxName(
                args.substring(spaceIdx + 1).trim());

        if (mailboxName == null || mailboxName.isEmpty()) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        MessageSet seqSet;
        try {
            seqSet = MessageSet.parse(seqSetStr);
        } catch (IllegalArgumentException e) {
            sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }

        if (selectedHandler != null) {
            MoveStateImpl moveState =
                    new MoveStateImpl(tag, seqSet, mailboxName, uid);
            if (uid) {
                selectedHandler.uidMove(moveState, store, selectedMailbox,
                        seqSet, mailboxName);
            } else {
                selectedHandler.move(moveState, store, selectedMailbox,
                        seqSet, mailboxName);
            }
            return;
        }

        executeMove(tag, selectedMailbox, seqSet, mailboxName, uid);
    }

    // -- FETCH execution --

    private void executeFetch(String tag, Mailbox mailbox,
            MessageSet seqSet, Set<String> fetchItems, boolean uid)
            throws IOException {
        if (rejectOutOfRange(tag, mailbox, seqSet, uid)) {
            return;
        }
        List<Integer> matching = resolveMatchingMessages(mailbox,
                seqSet, uid);

        if (!fetchItemsNeedContent(fetchItems)) {
            // FLAGS/UID/INTERNALDATE/RFC822.SIZE/BODYSTRUCTURE-only: every
            // item is already resident on the in-memory MessageDescriptor,
            // so there is no message content to open or load and no
            // literal to pace/stream -- the whole matching set can be
            // answered in one StorageExecutor job instead of one job per
            // message (issue #294). fetchNeedsSeen is always false here:
            // \Seen is only implicitly set by items that DO need content
            // (RFC822/RFC822.TEXT/BODY[] without .PEEK), which routes
            // through executeContentFetch below instead.
            executeContentFreeFetch(tag, mailbox, matching, fetchItems, uid);
            return;
        }

        boolean needsSeen = fetchNeedsSeen(fetchItems);
        FetchResponseWriter writer = new FetchResponseWriter(
                tag, mailbox, matching, fetchItems, uid, needsSeen);
        writer.writeNext();
    }

    /**
     * True when {@code fetchItems} includes anything that needs the
     * message's actual content (an uncached envelope, a full/partial
     * RFC822 rendering, or a BODY[...]/BODY.PEEK[...] section) -- as
     * opposed to metadata already sitting on the in-memory
     * {@code MessageDescriptor} (FLAGS, UID, INTERNALDATE, RFC822.SIZE,
     * BODYSTRUCTURE/BODY with no section).
     */
    private boolean fetchItemsNeedContent(Set<String> fetchItems) {
        for (String item : fetchItems) {
            String upper = item.toUpperCase(Locale.ENGLISH);
            if (upper.equals("ENVELOPE")
                    || upper.equals("RFC822")
                    || upper.equals("RFC822.HEADER")
                    || upper.equals("RFC822.TEXT")
                    || upper.startsWith("BODY[")
                    || upper.startsWith("BODY.PEEK[")
                    || upper.equals("BODYSTRUCTURE")
                    || upper.equals("BODY")
                    || isParsedSectionItem(item)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Answers a content-free FETCH (see {@link #fetchItemsNeedContent}) in
     * a single {@link StorageExecutor} submission covering every matched
     * message, rather than one submission per message. Response lines for
     * the whole matching set are accumulated into one buffer on the
     * storage thread -- the {@code Mailbox} accessors used here are
     * already required to be safe off-loop, the same as every other
     * {@code submitStorage} call in this class -- and sent back in a
     * single {@code endpoint.send} once ready.
     */
    private void executeContentFreeFetch(final String tag,
            final Mailbox mailbox, final List<Integer> matching,
            final Set<String> fetchItems, final boolean uid) {
        submitStorage(new Callable<byte[]>() {
            @Override
            public byte[] call() throws IOException {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (int i = 0; i < matching.size(); i++) {
                    int msgNum = matching.get(i).intValue();
                    long msgUid = resolveUid(mailbox, msgNum);
                    appendFetchResponse(out, mailbox, msgNum, msgUid,
                            fetchItems, uid, null);
                }
                return out.toByteArray();
            }
        }, new StorageExecutor.Callback<byte[]>() {
            @Override
            public void completed(byte[] responseBytes) {
                try {
                    if (responseBytes.length > 0) {
                        endpoint.send(ByteBuffer.wrap(responseBytes));
                    }
                    sendTaggedOk(tag, L10N.getString("imap.fetch_complete"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_fetch_completion").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                events().warn("warn.error_content_free_fetch").thrown(error).emit();
                try {
                    sendTaggedNo(tag, L10N.getString("imap.err.internal_error"));
                } catch (IOException e) {
                    events().warn("warn.failed_send_fetch_error").thrown(e).emit();
                }
            }
        });
    }

    /**
     * Chunked FETCH response writer with write-pacing.
     * Processes one message at a time and uses onWriteReady to pace
     * output, preventing unbounded netOut buffer growth when fetching
     * many or large messages.
     */
    private class FetchResponseWriter implements Runnable {
        private final String tag;
        private final Mailbox mailbox;
        private final List<Integer> matching;
        private final Set<String> fetchItems;
        private final boolean uid;
        private final boolean needsSeen;
        private int index;
        private final List<Integer> pendingSeen = new ArrayList<Integer>();
        private boolean preparing;

        FetchResponseWriter(String tag, Mailbox mailbox,
                List<Integer> matching, Set<String> fetchItems,
                boolean uid, boolean needsSeen) {
            this.tag = tag;
            this.mailbox = mailbox;
            this.matching = matching;
            this.fetchItems = fetchItems;
            this.uid = uid;
            this.needsSeen = needsSeen;
        }

        @Override
        public void run() {
            writeNext();
        }

        void writeNext() {
            if (preparing) {
                return;
            }
            try {
                if (index < matching.size()) {
                    final int msgNum = matching.get(index).intValue();
                    final List<Integer> seenBatch =
                            new ArrayList<Integer>(pendingSeen);
                    pendingSeen.clear();
                    preparing = true;

                    submitStorage(new Callable<PreparedFetch>() {
                        @Override
                        public PreparedFetch call() throws IOException {
                            for (int i = 0; i < seenBatch.size(); i++) {
                                int n = seenBatch.get(i).intValue();
                                try {
                                    mailbox.setFlags(n,
                                            EnumSet.of(Flag.SEEN), true);
                                } catch (Exception ignored) {
                                    // Flags not supported
                                }
                            }
                            return prepareFetchContent(mailbox, msgNum,
                                    fetchItems);
                        }
                    }, new StorageExecutor.Callback<PreparedFetch>() {
                        @Override
                        public void completed(PreparedFetch prep) {
                            preparing = false;
                            try {
                                emitPreparedFetch(msgNum, prep);
                            } catch (IOException e) {
                                failFetch(e);
                            }
                        }

                        @Override
                        public void failed(Throwable error) {
                            preparing = false;
                            failFetch(error);
                        }
                    });
                } else {
                    flushSeenAndFinish();
                }
            } catch (Exception e) {
                failFetch(e);
            }
        }

        private void emitPreparedFetch(int msgNum, PreparedFetch prep)
                throws IOException {
            long msgUid = resolveUid(mailbox, msgNum);
            String asyncItem = findStreamableLiteralItem(fetchItems);
            fetchSections = prep.sections;
            fetchStructure = prep.structure;

            if (asyncItem != null && prep.asyncContent != null) {
                sendFetchResponseAsync(mailbox, msgNum, msgUid, fetchItems,
                        uid, prep.asyncContent, prep.contentBytes,
                        new Runnable() {
                            @Override
                            public void run() {
                                advanceAfterFetch(msgNum);
                            }
                        });
                return;
            }

            sendFetchResponse(mailbox, msgNum, msgUid, fetchItems, uid,
                    prep.contentBytes);
            fetchSections = null;
            if (prep.asyncContent != null) {
                try {
                    prep.asyncContent.close();
                } catch (IOException e) {
                    LOGGER.log(Level.FINE,
                            L10N.getString("debug.error_closing_unused_async_content"), e);
                }
            }
            advanceAfterFetch(msgNum);
        }

        private void advanceAfterFetch(int msgNum) {
            if (needsSeen && !selectedReadOnly) {
                pendingSeen.add(Integer.valueOf(msgNum));
            }
            index++;
            if (index < matching.size()) {
                endpoint.onWriteReady(this);
            } else {
                flushSeenAndFinish();
            }
        }

        private void flushSeenAndFinish() {
            if (pendingSeen.isEmpty()) {
                finishFetch();
                return;
            }
            final List<Integer> seenBatch =
                    new ArrayList<Integer>(pendingSeen);
            pendingSeen.clear();
            preparing = true;
            submitStorage(new Callable<Void>() {
                @Override
                public Void call() {
                    for (int i = 0; i < seenBatch.size(); i++) {
                        int n = seenBatch.get(i).intValue();
                        try {
                            mailbox.setFlags(n,
                                    EnumSet.of(Flag.SEEN), true);
                        } catch (Exception ignored) {
                            // Flags not supported
                        }
                    }
                    return null;
                }
            }, new StorageExecutor.Callback<Void>() {
                @Override
                public void completed(Void result) {
                    preparing = false;
                    finishFetch();
                }

                @Override
                public void failed(Throwable error) {
                    preparing = false;
                    LOGGER.log(Level.FINE,
                            L10N.getString("debug.deferred_seen_update_failed"), error);
                    finishFetch();
                }
            });
        }

        private void finishFetch() {
            endpoint.onWriteReady(null);
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.fetch_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_fetch_completion").thrown(e).emit();
            }
        }

        private void failFetch(Throwable e) {
            events().warn("warn.error_chunked_fetch_write").thrown(e).emit();
            endpoint.onWriteReady(null);
            try {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.internal_error"));
            } catch (IOException e2) {
                events().warn("warn.failed_send_fetch_error").thrown(e2).emit();
            }
        }
    }

    /**
     * Content prepared off the SelectorLoop for one FETCH message.
     */
    private static final class PreparedFetch {
        final AsyncMessageContent asyncContent;
        final byte[] contentBytes;
        /** Extracted part sections and previews, keyed by FETCH item. */
        final Map<String, MimeSectionExtractor.Result> sections;
        /** Computed ENVELOPE / BODY / BODYSTRUCTURE, or null. */
        final MimeSectionExtractor.Structure structure;

        PreparedFetch(AsyncMessageContent asyncContent, byte[] contentBytes,
                Map<String, MimeSectionExtractor.Result> sections,
                MimeSectionExtractor.Structure structure) {
            this.asyncContent = asyncContent;
            this.contentBytes = contentBytes;
            this.sections = sections;
            this.structure = structure;
        }
    }

    /**
     * Opens async content and/or loads message bytes on a storage thread.
     * Never call from the SelectorLoop.
     */
    private PreparedFetch prepareFetchContent(Mailbox mailbox, int msgNum,
            Set<String> fetchItems) throws IOException {
        AsyncMessageContent async = mailbox.openAsyncContent(msgNum);
        try {
            boolean needBytes = fetchNeedsLoadedBytes(fetchItems, mailbox, msgNum);
            if (!needBytes && async.bodyOffset() < 0
                    && findStreamableLiteralItem(fetchItems) != null) {
                // HEADER/TEXT streaming needs bodyOffset; fall back to full load.
                needBytes = true;
            }
            byte[] bytes = null;
            if (needBytes) {
                bytes = loadMessageContentBytes(mailbox, msgNum);
            } else if (containsIgnoreCase(fetchItems, "RFC822.HEADER")) {
                // Only the header is asked for; do not read the body to give it
                bytes = loadMessageHeaderBytes(mailbox, msgNum);
            }
            Map<String, MimeSectionExtractor.Result> sections =
                    extractSections(mailbox, msgNum, fetchItems);
            MimeSectionExtractor.Structure structure =
                    computeStructure(mailbox, msgNum, fetchItems);
            return new PreparedFetch(async, bytes, sections, structure);
        } catch (IOException | RuntimeException e) {
            async.close();
            throw e;
        }
    }

    /**
     * Streams the message to compute ENVELOPE, BODY and BODYSTRUCTURE for
     * the items the mailbox descriptor cannot answer. Only the top-level
     * headers are read when just ENVELOPE is wanted.
     */
    private MimeSectionExtractor.Structure computeStructure(Mailbox mailbox,
            int msgNum, Set<String> fetchItems) throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        boolean cachedEnvelope = false;
        boolean cachedStructure = false;
        if (desc instanceof ImapMessageDescriptor) {
            ImapMessageDescriptor imapDesc = (ImapMessageDescriptor) desc;
            cachedEnvelope = imapDesc.getEnvelope() != null;
            cachedStructure = imapDesc.getBodyStructure() != null;
        }
        boolean wantEnvelope = false;
        boolean wantStructure = false;
        for (String item : fetchItems) {
            String upper = item.toUpperCase(Locale.ENGLISH);
            if (upper.equals("ENVELOPE") && !cachedEnvelope) {
                wantEnvelope = true;
            } else if ((upper.equals("BODYSTRUCTURE")
                    || upper.equals("BODY")) && !cachedStructure) {
                wantStructure = true;
            }
        }
        if (!wantEnvelope && !wantStructure) {
            return null;
        }
        ReadableByteChannel channel = pullChannel(mailbox, msgNum);
        try {
            return MimeSectionExtractor.structure(channel, !wantStructure);
        } finally {
            channel.close();
        }
    }

    /**
     * True for FETCH items answered by the MIME section parser: BODY
     * sections addressing a part by number or selecting header fields,
     * BINARY items and PREVIEW. The parser streams the message and stops
     * once the section is complete, so these never need the whole message in
     * memory.
     */
    private static boolean isParsedSectionItem(String item) {
        String upper = item.toUpperCase(Locale.ENGLISH);
        if (upper.equals("PREVIEW")) {
            return true;
        }
        if (upper.startsWith("BINARY[") || upper.startsWith("BINARY.PEEK[")
                || upper.startsWith("BINARY.SIZE[")) {
            return true;
        }
        if (upper.startsWith("BODY[") || upper.startsWith("BODY.PEEK[")) {
            int open = upper.indexOf('[');
            return open + 1 < upper.length()
                    && (Character.isDigit(upper.charAt(open + 1))
                        || upper.startsWith("HEADER.FIELDS", open + 1));
        }
        return false;
    }

    /** The text between the brackets of a BODY/BINARY item. */
    private static String sectionText(String item) {
        int open = item.indexOf('[');
        int close = item.indexOf(']', open);
        return item.substring(open + 1, close);
    }

    /** The {offset, count} of an item's partial suffix, or null. */
    private static long[] partialOf(String item) {
        int close = item.indexOf(']');
        if (close < 0 || close + 1 >= item.length()
                || item.charAt(close + 1) != '<') {
            return null;
        }
        int gt = item.indexOf('>', close + 1);
        if (gt < 0) {
            return null;
        }
        String partial = item.substring(close + 2, gt);
        int dot = partial.indexOf('.');
        if (dot <= 0) {
            return null;
        }
        try {
            return new long[] {
                Long.parseLong(partial.substring(0, dot)),
                Long.parseLong(partial.substring(dot + 1))
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Streams the message once per parsed-section item and keeps only the
     * requested section (or window of it). Runs on a storage thread.
     */
    private Map<String, MimeSectionExtractor.Result> extractSections(
            Mailbox mailbox, int msgNum, Set<String> fetchItems)
            throws IOException {
        Map<String, MimeSectionExtractor.Result> results = null;
        for (String item : fetchItems) {
            if (!isParsedSectionItem(item)) {
                continue;
            }
            if (results == null) {
                results = new HashMap<String, MimeSectionExtractor.Result>();
            }
            String upper = item.toUpperCase(Locale.ENGLISH);
            MimeSectionExtractor.Result result;
            if (upper.equals("PREVIEW")) {
                result = runExtraction(mailbox, msgNum,
                        MimeSectionSpec.preview(),
                        MimeSectionExtractor.Form.PREVIEW, -1, 0);
            } else {
                boolean binary = upper.startsWith("BINARY");
                MimeSectionSpec spec =
                        MimeSectionSpec.parse(sectionText(item), binary);
                if (spec == null) {
                    result = new MimeSectionExtractor.Result();
                } else {
                    MimeSectionExtractor.Form form = binary
                            ? MimeSectionExtractor.Form.BINARY
                            : MimeSectionExtractor.Form.BODY;
                    if (upper.startsWith("BINARY.SIZE[")) {
                        form = MimeSectionExtractor.Form.BINARY_SIZE;
                    }
                    long offset = -1;
                    long count = 0;
                    long[] partial = partialOf(item);
                    if (partial != null) {
                        offset = partial[0];
                        count = partial[1];
                    }
                    result = runExtraction(mailbox, msgNum, spec, form,
                            offset, count);
                }
            }
            results.put(item, result);
        }
        return results;
    }

    private MimeSectionExtractor.Result runExtraction(Mailbox mailbox,
            int msgNum, MimeSectionSpec spec, MimeSectionExtractor.Form form,
            long offset, long count) throws IOException {
        ReadableByteChannel channel = pullChannel(mailbox, msgNum);
        try {
            return MimeSectionExtractor.extract(channel, spec, form, offset,
                    count);
        } finally {
            channel.close();
        }
    }

    /**
     * True when FETCH items require a full in-memory copy (cannot be served
     * solely by streaming AsyncMessageContent).
     */
    private boolean fetchNeedsLoadedBytes(Set<String> fetchItems,
            Mailbox mailbox, int msgNum) throws IOException {
        for (String item : fetchItems) {
            String upper = item.toUpperCase(Locale.ENGLISH);
            if (upper.equals("ENVELOPE")) {
                continue;
            }
            if (isParsedSectionItem(item)) {
                continue;
            }
            if (upper.startsWith("BODY[") || upper.startsWith("BODY.PEEK[")) {
                int bo = upper.indexOf('[');
                int bc = upper.indexOf(']', bo);
                if (bo >= 0 && bc >= 0) {
                    String sec = upper.substring(bo + 1, bc);
                    if (sec.isEmpty() || sec.equals("HEADER")
                            || sec.equals("TEXT")) {
                        continue;
                    }
                    return true;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Streams an IMAP literal from an {@link AsyncMessageContent} source.
     * Reads chunks asynchronously and feeds them to the endpoint, using
     * {@code onWriteReady} for back-pressure.
     */
    private class AsyncLiteralWriter implements Runnable {

        private static final int CHUNK_SIZE = 32768;

        private final AsyncMessageContent content;
        private final long startOffset;
        private final long length;
        private final boolean closeWhenDone;
        private final Runnable completion;
        private long bytesWritten;

        AsyncLiteralWriter(AsyncMessageContent content,
                long startOffset, long length, boolean closeWhenDone,
                Runnable completion) {
            this.content = content;
            this.closeWhenDone = closeWhenDone;
            this.startOffset = startOffset;
            this.length = length;
            this.completion = completion;
        }

        @Override
        public void run() {
            writeNextChunk();
        }

        private void writeNextChunk() {
            long remaining = length - bytesWritten;
            if (remaining <= 0) {
                closeAndComplete();
                return;
            }
            int toRead = (int) Math.min(remaining, CHUNK_SIZE);
            ByteBuffer buf = ByteBufferPool.acquire(toRead);
            buf.limit(toRead);
            content.read(buf, startOffset + bytesWritten,
                    new CompletionHandler<Integer, ByteBuffer>() {
                @Override
                public void completed(Integer result,
                        ByteBuffer attachment) {
                    if (result == null || result <= 0) {
                        ByteBufferPool.release(attachment);
                        endpoint.execute(new Runnable() {
                            @Override
                            public void run() {
                                abortShortLiteral(null);
                            }
                        });
                        return;
                    }
                    bytesWritten += result;
                    attachment.flip();
                    endpoint.execute(new Runnable() {
                        @Override
                        public void run() {
                            endpoint.send(attachment);
                            ByteBufferPool.release(attachment);
                            if (bytesWritten >= length) {
                                closeAndComplete();
                            } else {
                                endpoint.onWriteReady(
                                        AsyncLiteralWriter.this);
                            }
                        }
                    });
                }

                @Override
                public void failed(Throwable exc,
                        ByteBuffer attachment) {
                    ByteBufferPool.release(attachment);
                    endpoint.execute(new Runnable() {
                        @Override
                        public void run() {
                            abortShortLiteral(exc);
                        }
                    });
                }
            });
        }

        /**
         * The content ended or failed before the announced literal length
         * was delivered. The client is waiting for exactly that many octets,
         * so the stream cannot be resynchronised: drop the connection
         * instead of sending the suffix and the tagged completion.
         */
        private void abortShortLiteral(Throwable cause) {
            events().warn("warn.async_literal_read_failed").thrown(cause).emit();
            try {
                content.close();
            } catch (IOException e) {
                events().warn("debug.error_closing_async_content").thrown(e).emit();
            }
            closeEndpoint();
        }

        private void closeAndComplete() {
            if (closeWhenDone) {
                try {
                    content.close();
                } catch (IOException e) {
                    events().warn("debug.error_closing_async_content").thrown(e).emit();
                }
            }
            completion.run();
        }
    }

    /**
     * Task to resume reading after an APPEND handler signals readiness.
     * Called by the AppendDataHandler when it is ready for more data.
     */
    private class AppendResumeTask implements Runnable {
        @Override
        public void run() {
            // the handler may call from any thread
            endpoint.execute(new Runnable() {
                @Override
                public void run() {
                    appendPaused = false;
                    if (compressed == null) {
                        endpoint.resumeRead();
                    } else if (holds == 0) {
                        scheduleInflate();
                    }
                }
            });
        }
    }

    private void sendFetchResponse(Mailbox mailbox, int msgNum,
            long msgUid, Set<String> fetchItems, boolean uid,
            byte[] contentBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        appendFetchResponse(out, mailbox, msgNum, msgUid, fetchItems, uid,
                contentBytes);
        endpoint.send(ByteBuffer.wrap(out.toByteArray()));
    }

    /**
     * Writes one message's {@code * n FETCH (...)} response line into
     * {@code out} without sending it -- the shared body behind
     * {@link #sendFetchResponse}, factored out so a batched FETCH (see
     * {@link #executeContentFreeFetch}) can accumulate many messages'
     * lines into one buffer before a single {@code endpoint.send}.
     */
    private void appendFetchResponse(ByteArrayOutputStream out, Mailbox mailbox,
            int msgNum, long msgUid, Set<String> fetchItems, boolean uid,
            byte[] contentBytes) throws IOException {
        out.write(("* " + msgNum + " FETCH (").getBytes(US_ASCII));

        boolean first = true;
        for (String item : fetchItems) {
            if (!first) {
                out.write(' ');
            }
            first = false;

            String upper = item.toUpperCase(Locale.ENGLISH);
            if (isParsedSectionItem(item)) {
                writeSectionItem(out, item);
            } else if (upper.equals("THREADID")) {
                out.write("THREADID NIL".getBytes(US_ASCII));
            } else if (upper.equals("FLAGS")) {
                writeFetchFlags(out, mailbox, msgNum);
            } else if (upper.equals("UID")) {
                out.write(("UID " + msgUid).getBytes(US_ASCII));
            } else if (upper.equals("RFC822.SIZE")) {
                writeFetchSize(out, mailbox, msgNum);
            } else if (upper.equals("INTERNALDATE")) {
                writeFetchInternalDate(out, mailbox, msgNum);
            } else if (upper.equals("EMAILID")) {
                writeFetchEmailId(out, mailbox, msgNum);
            } else if (upper.equals("ENVELOPE")) {
                writeFetchEnvelope(out, mailbox, msgNum, contentBytes);
            } else if (upper.equals("BODYSTRUCTURE")) {
                writeFetchBodyStructure(out, mailbox, msgNum, true);
            } else if (upper.equals("BODY") && !item.contains("[")) {
                writeFetchBodyStructure(out, mailbox, msgNum, false);
            } else if (upper.equals("RFC822")) {
                writeFetchLiteral(out, "RFC822", contentBytes,
                        FetchSection.FULL);
            } else if (upper.equals("RFC822.HEADER")) {
                writeFetchLiteral(out, "RFC822.HEADER", contentBytes,
                        FetchSection.HEADER);
            } else if (upper.equals("RFC822.TEXT")) {
                writeFetchLiteral(out, "RFC822.TEXT", contentBytes,
                        FetchSection.TEXT);
            } else if (upper.startsWith("BODY[")
                    || upper.startsWith("BODY.PEEK[")) {
                writeFetchBodySection(out, item, contentBytes);
            }
        }

        if (uid && !containsFetchItem(fetchItems, "UID")) {
            if (!first) {
                out.write(' ');
            }
            first = false;
            out.write(("UID " + msgUid).getBytes(US_ASCII));
        }

        // CONDSTORE: include MODSEQ in FETCH responses
        if (condstoreEnabled) {
            long modSeq = mailbox.getModSeq(msgNum);
            if (modSeq > 0) {
                if (!first) {
                    out.write(' ');
                }
                out.write(("MODSEQ (" + modSeq + ")")
                        .getBytes(US_ASCII));
            }
        }

        out.write(")\r\n".getBytes(US_ASCII));
    }

    /**
     * Resolves the async literal range for a body section specifier.
     * Returns a three-element array {@code [startOffset, length, origin]},
     * the last being the offset within the section to echo for a partial
     * fetch, or {@code null} when the section cannot be served via async streaming
     * (e.g. HEADER.FIELDS filtering that requires parsing).
     */
    private long[] resolveAsyncLiteralRange(AsyncMessageContent content,
            String sectionUpper, long partialOffset, long partialLength) {
        long start;
        long len;
        if (sectionUpper.isEmpty()) {
            start = 0;
            len = content.size();
        } else if (sectionUpper.equals("HEADER")) {
            long bodyOff = content.bodyOffset();
            if (bodyOff < 0) {
                return null;
            }
            start = 0;
            len = bodyOff;
        } else if (sectionUpper.equals("TEXT")) {
            long bodyOff = content.bodyOffset();
            if (bodyOff < 0) {
                return null;
            }
            start = bodyOff;
            len = content.size() - bodyOff;
        } else {
            return null;
        }

        long origin = 0;
        if (partialOffset >= 0 && partialLength >= 0) {
            long adjOffset = Math.min(partialOffset, len);
            long adjLength = Math.min(partialLength, len - adjOffset);
            start += adjOffset;
            len = adjLength;
            origin = adjOffset;
        }
        return new long[] { start, len, origin };
    }

    /**
     * Identifies the first streamable literal item in a FETCH item set
     * and returns its section specifier string (upper-cased), or null
     * if no item qualifies for async streaming.
     */
    private String findStreamableLiteralItem(Set<String> fetchItems) {
        for (String item : fetchItems) {
            if (isStreamableLiteralItem(item)) {
                return item;
            }
        }
        return null;
    }

    /**
     * True for a FETCH item whose literal is sent straight from the message
     * content: RFC822, RFC822.TEXT and BODY[], BODY[HEADER] and BODY[TEXT].
     */
    private static boolean isStreamableLiteralItem(String item) {
        String upper = item.toUpperCase(Locale.ENGLISH);
        if (upper.equals("RFC822") || upper.equals("RFC822.TEXT")) {
            return true;
        }
        if (upper.startsWith("BODY[") || upper.startsWith("BODY.PEEK[")) {
            int bo = upper.indexOf('[');
            int bc = upper.indexOf(']', bo);
            if (bo >= 0 && bc >= 0) {
                String sec = upper.substring(bo + 1, bc);
                return sec.isEmpty() || sec.equals("HEADER")
                        || sec.equals("TEXT");
            }
        }
        return false;
    }

    /**
     * Sends a FETCH response using async content streaming for the body
     * literal. The prefix (metadata + literal header) is sent
     * synchronously, then the literal body is streamed via
     * {@link AsyncLiteralWriter}, and on completion the suffix is sent.
     */
    private void sendFetchResponseAsync(Mailbox mailbox, int msgNum,
            long msgUid, Set<String> fetchItems, boolean uid,
            AsyncMessageContent asyncContent,
            byte[] contentBytes, Runnable onComplete) throws IOException {
        // The response is a run of byte pieces and streamed literal
        // ranges ({start, length} of the content), sent in order
        List<Object> pieces = new ArrayList<Object>();
        boolean streamed = false;
        ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        boolean first = true;

        prefix.write(("* " + msgNum + " FETCH (").getBytes(US_ASCII));

        for (String item : fetchItems) {
            ByteArrayOutputStream target = prefix;
            if (!first) {
                target.write(' ');
            }
            first = false;

            String upper = item.toUpperCase(Locale.ENGLISH);

            if (isStreamableLiteralItem(item)) {
                long[] asyncRange = null;
                String asyncItemHeader = null;
                FetchSection section;
                long partialOffset = -1;
                long partialLength = -1;

                if (upper.equals("RFC822")) {
                    asyncItemHeader = "RFC822";
                    section = FetchSection.FULL;
                } else if (upper.equals("RFC822.TEXT")) {
                    asyncItemHeader = "RFC822.TEXT";
                    section = FetchSection.TEXT;
                } else {
                    int bo = item.indexOf('[');
                    int bc = item.indexOf(']', bo);
                    String sec = item.substring(bo + 1, bc);
                    asyncItemHeader = bodyResponseName(item, bc);
                    if (bc + 1 < item.length()
                            && item.charAt(bc + 1) == '<') {
                        int ac = item.indexOf('>', bc + 1);
                        if (ac > 0) {
                            String p = item.substring(bc + 2, ac);
                            int di = p.indexOf('.');
                            if (di > 0) {
                                partialOffset = Long.parseLong(
                                        p.substring(0, di));
                                partialLength = Long.parseLong(
                                        p.substring(di + 1));
                            }
                        }
                    }
                    section = FetchSection.FULL;
                    String secUp = sec.toUpperCase(Locale.ENGLISH);
                    if (secUp.equals("HEADER")) {
                        section = FetchSection.HEADER;
                    } else if (secUp.equals("TEXT")) {
                        section = FetchSection.TEXT;
                    }
                }

                String sectionKey;
                switch (section) {
                    case HEADER:
                        sectionKey = "HEADER";
                        break;
                    case TEXT:
                        sectionKey = "TEXT";
                        break;
                    default:
                        sectionKey = "";
                        break;
                }
                asyncRange = resolveAsyncLiteralRange(asyncContent,
                        sectionKey, partialOffset, partialLength);

                if (asyncRange != null) {
                    if (partialOffset >= 0 && partialLength >= 0) {
                        long adjOff = asyncRange[2];
                        prefix.write((asyncItemHeader + "<"
                                + adjOff + "> {"
                                + asyncRange[1] + "}\r\n")
                                .getBytes(US_ASCII));
                    } else {
                        prefix.write((asyncItemHeader + " {"
                                + asyncRange[1] + "}\r\n")
                                .getBytes(US_ASCII));
                    }
                    pieces.add(prefix.toByteArray());
                    pieces.add(asyncRange);
                    prefix = new ByteArrayOutputStream();
                    streamed = true;
                    first = false;
                    continue;
                }

                writeFetchLiteral(prefix, asyncItemHeader, contentBytes,
                        section);
                continue;
            }

            if (isParsedSectionItem(item)) {
                writeSectionItem(target, item);
            } else if (upper.equals("THREADID")) {
                target.write("THREADID NIL".getBytes(US_ASCII));
            } else if (upper.equals("FLAGS")) {
                writeFetchFlags(target, mailbox, msgNum);
            } else if (upper.equals("UID")) {
                target.write(("UID " + msgUid).getBytes(US_ASCII));
            } else if (upper.equals("RFC822.SIZE")) {
                writeFetchSize(target, mailbox, msgNum);
            } else if (upper.equals("INTERNALDATE")) {
                writeFetchInternalDate(target, mailbox, msgNum);
            } else if (upper.equals("EMAILID")) {
                writeFetchEmailId(target, mailbox, msgNum);
            } else if (upper.equals("ENVELOPE")) {
                writeFetchEnvelope(target, mailbox, msgNum, contentBytes);
            } else if (upper.equals("BODYSTRUCTURE")) {
                writeFetchBodyStructure(target, mailbox, msgNum, true);
            } else if (upper.equals("BODY") && !item.contains("[")) {
                writeFetchBodyStructure(target, mailbox, msgNum, false);
            } else if (upper.equals("RFC822")) {
                writeFetchLiteral(target, "RFC822", contentBytes,
                        FetchSection.FULL);
            } else if (upper.equals("RFC822.HEADER")) {
                writeFetchLiteral(target, "RFC822.HEADER", contentBytes,
                        FetchSection.HEADER);
            } else if (upper.equals("RFC822.TEXT")) {
                writeFetchLiteral(target, "RFC822.TEXT", contentBytes,
                        FetchSection.TEXT);
            } else if (upper.startsWith("BODY[")
                    || upper.startsWith("BODY.PEEK[")) {
                writeFetchBodySection(target, item, contentBytes);
            }
        }

        if (uid && !containsFetchItem(fetchItems, "UID")) {
            ByteArrayOutputStream target = prefix;
            if (!first) {
                target.write(' ');
            }
            first = false;
            target.write(("UID " + msgUid).getBytes(US_ASCII));
        }

        // CONDSTORE: include MODSEQ in async FETCH responses
        if (condstoreEnabled) {
            long modSeq = mailbox.getModSeq(msgNum);
            if (modSeq > 0) {
                ByteArrayOutputStream target = prefix;
                if (!first) {
                    target.write(' ');
                }
                target.write(("MODSEQ (" + modSeq + ")")
                        .getBytes(US_ASCII));
            }
        }

        prefix.write(")\r\n".getBytes(US_ASCII));
        pieces.add(prefix.toByteArray());
        if (!streamed) {
            endpoint.send(ByteBuffer.wrap((byte[]) pieces.get(0)));
            try {
                asyncContent.close();
            } catch (IOException e) {
                events().warn("debug.error_closing_unused_async_content").thrown(e).emit();
            }
            onComplete.run();
            return;
        }
        sendFetchPieces(pieces, 0, asyncContent, onComplete);
    }

    /**
     * Sends the pieces of a FETCH response from the given one on: byte
     * pieces at once, and each streamed range through a writer that carries
     * on with the next piece when the range has been sent. The content is
     * closed after its last range.
     */
    private void sendFetchPieces(final List<Object> pieces, int from,
            final AsyncMessageContent content, final Runnable onComplete) {
        int i = from;
        while (i < pieces.size()) {
            Object piece = pieces.get(i);
            if (piece instanceof byte[]) {
                endpoint.send(ByteBuffer.wrap((byte[]) piece));
                i++;
                continue;
            }
            long[] range = (long[]) piece;
            final int next = i + 1;
            boolean lastRange = true;
            for (int j = next; j < pieces.size(); j++) {
                if (pieces.get(j) instanceof long[]) {
                    lastRange = false;
                    break;
                }
            }
            AsyncLiteralWriter writer = new AsyncLiteralWriter(content,
                    range[0], range[1], lastRange, new Runnable() {
                        @Override
                        public void run() {
                            sendFetchPieces(pieces, next, content, onComplete);
                        }
                    });
            endpoint.onWriteReady(writer);
            return;
        }
        onComplete.run();
    }

    private void writeFetchFlags(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum) throws IOException {
        Set<Flag> flags = mailbox.getFlags(msgNum);
        out.write(("FLAGS (" + formatFlags(flags) + ")")
                .getBytes(US_ASCII));
    }

    private void writeFetchSize(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum) throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        long size = (desc != null) ? desc.getSize() : 0;
        out.write(("RFC822.SIZE " + size).getBytes(US_ASCII));
    }

    private void writeFetchInternalDate(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum) throws IOException {
        OffsetDateTime date = resolveInternalDate(mailbox, msgNum);
        out.write(("INTERNALDATE \"" + formatInternalDate(date)
                + "\"").getBytes(US_ASCII));
    }

    /**
     * Writes the RFC 8474 {@code EMAILID (<objectid>)} FETCH data item.
     * When the backend has no EMAILID for this message (not computed
     * yet, or unsupported), writes an empty parenthesised list rather
     * than omitting the item entirely, since the client explicitly
     * requested it.
     */
    private void writeFetchEmailId(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum) throws IOException {
        String emailId = mailbox.getEmailId(msgNum);
        out.write("EMAILID (".getBytes(US_ASCII));
        if (emailId != null) {
            out.write(emailId.getBytes(US_ASCII));
        }
        out.write(')');
    }

    private void writeFetchEnvelope(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum, byte[] contentBytes)
            throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        if (desc instanceof ImapMessageDescriptor) {
            ImapMessageDescriptor imapDesc =
                    (ImapMessageDescriptor) desc;
            ImapMessageDescriptor.Envelope env =
                    imapDesc.getEnvelope();
            if (env != null) {
                out.write("ENVELOPE ".getBytes(US_ASCII));
                out.write(formatEnvelopeFromDescriptor(env)
                        .getBytes(US_ASCII));
                return;
            }
        }

        if (fetchStructure != null && fetchStructure.envelope != null) {
            out.write("ENVELOPE ".getBytes(US_ASCII));
            out.write(fetchStructure.envelope.getBytes(
                    StandardCharsets.ISO_8859_1));
            return;
        }
        if (contentBytes == null) {
            out.write("ENVELOPE NIL".getBytes(US_ASCII));
            return;
        }
        byte[] headerBytes = extractHeaders(contentBytes);
        String headers = new String(headerBytes, US_ASCII);
        out.write("ENVELOPE ".getBytes(US_ASCII));
        out.write(formatEnvelopeFromHeaders(headers)
                .getBytes(US_ASCII));
    }

    private void writeFetchBodyStructure(ByteArrayOutputStream out,
            Mailbox mailbox, int msgNum, boolean extensible)
            throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        if (desc instanceof ImapMessageDescriptor) {
            ImapMessageDescriptor imapDesc =
                    (ImapMessageDescriptor) desc;
            ImapMessageDescriptor.BodyStructure bs =
                    imapDesc.getBodyStructure();
            if (bs != null) {
                String name = extensible ? "BODYSTRUCTURE" : "BODY";
                out.write((name + " ").getBytes(US_ASCII));
                out.write(formatBodyStructureFromDescriptor(bs,
                        extensible).getBytes(US_ASCII));
                return;
            }
        }

        if (fetchStructure != null) {
            String wire = extensible ? fetchStructure.bodyStructure
                    : fetchStructure.body;
            if (wire != null) {
                String label = extensible ? "BODYSTRUCTURE " : "BODY ";
                out.write(label.getBytes(US_ASCII));
                out.write(wire.getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
        }

        long size = (desc != null) ? desc.getSize() : 0;
        String name = extensible ? "BODYSTRUCTURE" : "BODY";
        out.write((name + " (\"text\" \"plain\""
                + " (\"charset\" \"us-ascii\")"
                + " NIL NIL \"7bit\" " + size + " 0)")
                .getBytes(US_ASCII));
    }

    enum FetchSection { FULL, HEADER, TEXT }

    private void writeFetchLiteral(ByteArrayOutputStream out,
            String itemName, byte[] contentBytes, FetchSection section)
            throws IOException {
        byte[] content = contentBytes != null ? contentBytes : new byte[0];
        byte[] data;
        switch (section) {
            case HEADER:
                data = extractHeaders(content);
                break;
            case TEXT:
                data = extractBody(content);
                break;
            default:
                data = content;
                break;
        }
        out.write((itemName + " {" + data.length + "}\r\n")
                .getBytes(US_ASCII));
        out.write(data);
    }

    /**
     * The data item name to use in a FETCH response for the requested
     * {@code BODY[...]} or {@code BODY.PEEK[...]} item: the {@code .PEEK}
     * form is request-only (RFC 9051 section 7.5.2), so it is reported as
     * {@code BODY[...]}.
     *
     * @param item the requested item
     * @param bracketClose the index of the closing bracket in {@code item}
     */
    private static String bodyResponseName(String item, int bracketClose) {
        String name = item.substring(0, bracketClose + 1);
        if (name.regionMatches(true, 0, "BODY.PEEK[", 0, 10)) {
            return "BODY" + name.substring(9);
        }
        if (name.regionMatches(true, 0, "BINARY.PEEK[", 0, 12)) {
            return "BINARY" + name.substring(11);
        }
        return name;
    }

    /**
     * Writes a BODY[part], BINARY, BINARY.SIZE or PREVIEW item from the
     * sections extracted for the current message (NIL when the part does
     * not exist or cannot be represented).
     */
    private void writeSectionItem(ByteArrayOutputStream out, String item)
            throws IOException {
        String upper = item.toUpperCase(Locale.ENGLISH);
        MimeSectionExtractor.Result result = null;
        if (fetchSections != null) {
            result = fetchSections.get(item);
        }
        boolean available = result != null && result.available;
        if (upper.equals("PREVIEW")) {
            out.write("PREVIEW ".getBytes(US_ASCII));
            if (!available) {
                out.write("NIL".getBytes(US_ASCII));
            } else {
                writeQuotedOrLiteral(out, result.data);
            }
            return;
        }
        int close = item.indexOf(']');
        String name = bodyResponseName(item, close);
        if (upper.startsWith("BINARY.SIZE[")) {
            out.write((name + " " + (available ? result.size : 0))
                    .getBytes(US_ASCII));
            return;
        }
        if (!available) {
            out.write((name + " NIL").getBytes(US_ASCII));
            return;
        }
        if (partialOf(item) != null) {
            out.write((name + "<" + result.origin + "> {"
                    + result.data.length + "}\r\n").getBytes(US_ASCII));
        } else {
            out.write((name + " {" + result.data.length + "}\r\n")
                    .getBytes(US_ASCII));
        }
        out.write(result.data);
    }

    private void writeQuotedOrLiteral(ByteArrayOutputStream out, byte[] text)
            throws IOException {
        boolean plain = true;
        for (int i = 0; i < text.length; i++) {
            if (text[i] < 0x20 || text[i] >= 0x7f) {
                plain = false;
                break;
            }
        }
        if (!plain) {
            out.write(("{" + text.length + "}\r\n").getBytes(US_ASCII));
            out.write(text);
            return;
        }
        out.write('"');
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '"' || text[i] == '\\') {
                out.write('\\');
            }
            out.write(text[i]);
        }
        out.write('"');
    }

    private void writeFetchBodySection(ByteArrayOutputStream out,
            String item, byte[] contentBytes) throws IOException {
        int bracketOpen = item.indexOf('[');
        int bracketClose = item.indexOf(']', bracketOpen);
        if (bracketOpen < 0 || bracketClose < 0) {
            return;
        }

        String section = item.substring(bracketOpen + 1, bracketClose);
        String sectionUpper = section.toUpperCase(Locale.ENGLISH);

        long partialOffset = -1;
        long partialLength = -1;
        if (bracketClose + 1 < item.length()
                && item.charAt(bracketClose + 1) == '<') {
            int angleClose = item.indexOf('>', bracketClose + 1);
            if (angleClose > 0) {
                String partial = item.substring(
                        bracketClose + 2, angleClose);
                int dotIdx = partial.indexOf('.');
                if (dotIdx > 0) {
                    partialOffset = Long.parseLong(
                            partial.substring(0, dotIdx));
                    partialLength = Long.parseLong(
                            partial.substring(dotIdx + 1));
                }
            }
        }

        byte[] content = contentBytes != null ? contentBytes : new byte[0];
        byte[] data;
        if (sectionUpper.isEmpty()) {
            data = content;
        } else if (sectionUpper.equals("HEADER")) {
            data = extractHeaders(content);
        } else if (sectionUpper.equals("TEXT")) {
            data = extractBody(content);
        } else if (sectionUpper.startsWith("HEADER.FIELDS.NOT ")) {
            Set<String> fields = parseHeaderFieldNames(
                    section.substring("HEADER.FIELDS.NOT ".length()));
            data = extractHeaderFieldsNot(content, fields);
        } else if (sectionUpper.startsWith("HEADER.FIELDS ")) {
            Set<String> fields = parseHeaderFieldNames(
                    section.substring("HEADER.FIELDS ".length()));
            data = extractHeaderFields(content, fields);
        } else if (sectionUpper.equals("MIME")) {
            data = extractHeaders(content);
        } else {
            data = content;
        }

        if (partialOffset >= 0 && partialLength >= 0) {
            int offset = (int) Math.min(partialOffset, data.length);
            int length = (int) Math.min(partialLength,
                    data.length - offset);
            byte[] partial = new byte[length];
            System.arraycopy(data, offset, partial, 0, length);
            String origin = "<" + offset + ">";
            out.write((bodyResponseName(item, bracketClose)
                    + origin + " {" + length + "}\r\n")
                    .getBytes(US_ASCII));
            out.write(partial);
        } else {
            out.write((bodyResponseName(item, bracketClose)
                    + " {" + data.length + "}\r\n")
                    .getBytes(US_ASCII));
            out.write(data);
        }
    }

    // -- STORE execution --

    private void executeStore(final String tag, final Mailbox mailbox,
            MessageSet seqSet, final StoreAction action,
            final Set<Flag> flags, final boolean silent, boolean uid,
            final long unchangedSince) throws IOException {
        if (rejectOutOfRange(tag, mailbox, seqSet, uid)) {
            return;
        }
        final List<Integer> matching = resolveMatchingMessages(mailbox,
                seqSet, uid);
        final boolean condstore = condstoreEnabled;

        submitStorage(new Callable<StoreResult>() {
            @Override
            public StoreResult call() throws IOException {
                List<String> fetchLines = new ArrayList<String>();
                List<Long> modifiedUids = (unchangedSince >= 0)
                        ? new ArrayList<Long>() : null;

                for (int i = 0; i < matching.size(); i++) {
                    int msgNum = matching.get(i).intValue();
                    if (unchangedSince >= 0) {
                        long modSeq = mailbox.getModSeq(msgNum);
                        if (modSeq > unchangedSince) {
                            long msgUid = mailbox.getUid(msgNum);
                            modifiedUids.add(Long.valueOf(msgUid));
                            continue;
                        }
                    }

                    switch (action) {
                        case REPLACE:
                            mailbox.replaceFlags(msgNum, flags);
                            break;
                        case ADD:
                            mailbox.setFlags(msgNum, flags, true);
                            break;
                        case REMOVE:
                            mailbox.setFlags(msgNum, flags, false);
                            break;
                    }
                    if (!silent) {
                        Set<Flag> newFlags = mailbox.getFlags(msgNum);
                        if (condstore) {
                            long modSeq = mailbox.getModSeq(msgNum);
                            fetchLines.add(msgNum + " FETCH (FLAGS ("
                                    + formatFlags(newFlags)
                                    + ") MODSEQ (" + modSeq + "))");
                        } else {
                            fetchLines.add(msgNum + " FETCH (FLAGS ("
                                    + formatFlags(newFlags) + "))");
                        }
                    }
                }
                return new StoreResult(fetchLines, modifiedUids);
            }
        }, new StorageExecutor.Callback<StoreResult>() {
            @Override
            public void completed(StoreResult result) {
                try {
                    for (String line : result.fetchLines) {
                        sendUntagged(line);
                    }
                    if (result.modifiedUids != null
                            && !result.modifiedUids.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < result.modifiedUids.size();
                                i++) {
                            if (i > 0) {
                                sb.append(',');
                            }
                            sb.append(result.modifiedUids.get(i));
                        }
                        sendTaggedOk(tag, "[MODIFIED " + sb + "] "
                                + L10N.getString("imap.store_complete"));
                    } else {
                        sendTaggedOk(tag,
                                L10N.getString("imap.store_complete"));
                    }
                } catch (IOException e) {
                    events().warn("warn.failed_send_store_response").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (error instanceof UnsupportedOperationException) {
                    sendTaggedNoQuietly(tag, "imap.err.read_only");
                } else {
                    events().warn("warn.store_failed").thrown(error).emit();
                    recordSessionException(error);
                    sendTaggedNoQuietly(tag, "imap.err.internal_error");
                }
            }
        });
    }

    private static final class StoreResult {
        final List<String> fetchLines;
        final List<Long> modifiedUids;

        StoreResult(List<String> fetchLines, List<Long> modifiedUids) {
            this.fetchLines = fetchLines;
            this.modifiedUids = modifiedUids;
        }
    }

    // -- COPY execution --

    private void executeCopy(final String tag, final Mailbox mailbox,
            MessageSet seqSet, final String targetMailboxName, boolean uid)
            throws IOException {
        if (rejectOutOfRange(tag, mailbox, seqSet, uid)) {
            return;
        }
        // resolveMatchingMessages reads in-memory sequence state, so it stays
        // on the loop. The copy itself (reading source message bodies, opening
        // and writing the target) is blocking disk I/O and is offloaded.
        final List<Integer> matching = resolveMatchingMessages(mailbox,
                seqSet, uid);
        final MailboxStore currentStore = store;

        submitStorage(new Callable<CopyResult>() {
            @Override
            public CopyResult call() throws IOException {
                Map<Integer, Long> uidMap = currentStore.copyMessages(mailbox,
                        matching, targetMailboxName);
                long uidValidity = 0;
                if (uidMap != null && !uidMap.isEmpty()) {
                    Mailbox target = currentStore.openMailbox(
                            targetMailboxName, true);
                    try {
                        uidValidity = target.getUidValidity();
                    } finally {
                        target.close(false);
                    }
                }
                return new CopyResult(uidMap, uidValidity);
            }
        }, new StorageExecutor.Callback<CopyResult>() {
            @Override
            public void completed(CopyResult result) {
                try {
                    if (result.uidMap != null && !result.uidMap.isEmpty()) {
                        String[] uids = buildCopyUidLists(mailbox,
                                result.uidMap);
                        sendTaggedOk(tag, "[COPYUID " + result.uidValidity
                                + " " + uids[0] + " " + uids[1] + "] "
                                + L10N.getString("imap.copy_complete"));
                    } else {
                        sendTaggedOk(tag,
                                L10N.getString("imap.copy_complete"));
                    }
                } catch (IOException e) {
                    events().warn("warn.failed_send_copy_reply").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (!(error instanceof UnsupportedOperationException)) {
                    events().warn("warn.copy_failed").thrown(error).emit();
                }
                sendTaggedNoQuietly(tag, "[TRYCREATE] ",
                        "imap.err.mailbox_not_found");
            }
        });
    }

    /**
     * Holds the outcome of an offloaded COPY/MOVE: the source-&gt;target UID map
     * and the target mailbox's UIDVALIDITY (for the COPYUID response code).
     */
    private static final class CopyResult {
        final Map<Integer, Long> uidMap;
        final long uidValidity;

        CopyResult(Map<Integer, Long> uidMap, long uidValidity) {
            this.uidMap = uidMap;
            this.uidValidity = uidValidity;
        }
    }

    /**
     * Builds the source and destination UID lists for a COPYUID response from
     * a copy/move UID map. Reads in-memory source UIDs, so must run on the loop.
     *
     * @return a two-element array: {@code [sourceUids, destUids]}
     */
    private String[] buildCopyUidLists(Mailbox mailbox,
            Map<Integer, Long> uidMap) throws IOException {
        StringBuilder srcUids = new StringBuilder();
        StringBuilder destUids = new StringBuilder();
        boolean first = true;
        for (Map.Entry<Integer, Long> entry : uidMap.entrySet()) {
            if (!first) {
                srcUids.append(',');
                destUids.append(',');
            }
            first = false;
            long srcUid = resolveUid(mailbox, entry.getKey().intValue());
            srcUids.append(srcUid);
            destUids.append(entry.getValue());
        }
        return new String[] { srcUids.toString(), destUids.toString() };
    }

    // -- MOVE execution --

    private void executeMove(final String tag, final Mailbox mailbox,
            MessageSet seqSet, final String targetMailboxName, boolean uid)
            throws IOException {
        if (rejectOutOfRange(tag, mailbox, seqSet, uid)) {
            return;
        }
        final List<Integer> matching = resolveMatchingMessages(mailbox,
                seqSet, uid);

        // Resolve UIDs before the move (needed for QRESYNC VANISHED); this
        // reads in-memory state and must happen on the loop before the source
        // messages are removed off-loop.
        final List<Long> movedUids;
        if (qresyncEnabled) {
            movedUids = new ArrayList<Long>();
            for (int i = 0; i < matching.size(); i++) {
                movedUids.add(resolveUid(mailbox,
                        matching.get(i).intValue()));
            }
        } else {
            movedUids = null;
        }
        final MailboxStore currentStore = store;

        submitStorage(new Callable<CopyResult>() {
            @Override
            public CopyResult call() throws IOException {
                Map<Integer, Long> uidMap = currentStore.moveMessages(mailbox,
                        matching, targetMailboxName);
                long uidValidity = 0;
                if (uidMap != null && !uidMap.isEmpty()) {
                    Mailbox target = currentStore.openMailbox(
                            targetMailboxName, true);
                    try {
                        uidValidity = target.getUidValidity();
                    } finally {
                        target.close(false);
                    }
                }
                return new CopyResult(uidMap, uidValidity);
            }
        }, new StorageExecutor.Callback<CopyResult>() {
            @Override
            public void completed(CopyResult result) {
                try {
                    if (qresyncEnabled && movedUids != null
                            && !movedUids.isEmpty()) {
                        StringBuilder sb = new StringBuilder("VANISHED ");
                        for (int i = 0; i < movedUids.size(); i++) {
                            if (i > 0) {
                                sb.append(',');
                            }
                            sb.append(movedUids.get(i));
                        }
                        sendUntagged(sb.toString());
                    } else if (!qresyncEnabled) {
                        for (int i = matching.size() - 1; i >= 0; i--) {
                            int msgNum = matching.get(i).intValue();
                            sendUntagged(msgNum + " EXPUNGE");
                        }
                    }

                    if (result.uidMap != null && !result.uidMap.isEmpty()) {
                        String[] uids = buildCopyUidLists(mailbox,
                                result.uidMap);
                        sendTaggedOk(tag, "[COPYUID " + result.uidValidity
                                + " " + uids[0] + " " + uids[1] + "] "
                                + L10N.getString("imap.move_complete"));
                    } else {
                        sendTaggedOk(tag,
                                L10N.getString("imap.move_complete"));
                    }
                } catch (IOException e) {
                    events().warn("warn.failed_send_move_reply").thrown(e).emit();
                }
            }

            @Override
            public void failed(Throwable error) {
                if (!(error instanceof UnsupportedOperationException)) {
                    events().warn("warn.move_failed").thrown(error).emit();
                }
                sendTaggedNoQuietly(tag, "[TRYCREATE] ",
                        "imap.err.mailbox_not_found");
            }
        });
    }

    // -- FETCH/STORE/COPY/MOVE helpers --

    /**
     * RFC 9051 section 9: a message sequence number, as opposed to a UID,
     * that is greater than the number of messages is an error. Answers BAD
     * and returns true if the set names one. A range that ends in
     * {@code *} is not an error, since {@code *} is the last message.
     */
    private boolean rejectOutOfRange(String tag, Mailbox mailbox,
            MessageSet seqSet, boolean uid) throws IOException {
        if (uid) {
            return false;
        }
        int count = mailbox.getMessageCount();
        for (MessageSet.Range range : seqSet.getRanges()) {
            if (range.getStart() == MessageSet.WILDCARD
                    || range.getEnd() == MessageSet.WILDCARD) {
                continue;
            }
            if (range.getStart() > count || range.getEnd() > count) {
                sendTaggedBad(tag, L10N.getString("imap.err.invalid_sequence_set"));
                return true;
            }
        }
        return false;
    }

    private List<Integer> resolveMatchingMessages(Mailbox mailbox,
            MessageSet seqSet, boolean uid) throws IOException {
        if (uid) {
            long lastUid = mailbox.getUidNext() - 1;
            return uidIndexFor(mailbox).resolve(seqSet, lastUid);
        }

        return SequenceSetResolver.resolve(mailbox, seqSet);
    }

    private UidSequenceIndex uidIndexFor(Mailbox mailbox) throws IOException {
        int msgCount = mailbox.getMessageCount();
        long uidNext = mailbox.getUidNext();
        if (uidSequenceIndex != null && uidIndexMailbox == mailbox
                && uidIndexMessageCount == msgCount
                && uidIndexUidNext == uidNext) {
            return uidSequenceIndex;
        }
        uidSequenceIndex = UidSequenceIndex.build(mailbox);
        uidIndexMailbox = mailbox;
        uidIndexMessageCount = msgCount;
        uidIndexUidNext = uidNext;
        return uidSequenceIndex;
    }

    private long resolveUid(Mailbox mailbox, int msgNum)
            throws IOException {
        return mailbox.getUid(msgNum);
    }

    private OffsetDateTime resolveInternalDate(Mailbox mailbox,
            int msgNum) throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        if (desc != null) {
            OffsetDateTime date = desc.getInternalDate();
            if (date != null) {
                return date;
            }
        }
        return OffsetDateTime.now();
    }

    private static final DateTimeFormatter INTERNAL_DATE_FORMAT =
            DateTimeFormatter.ofPattern(
                    "dd-MMM-yyyy HH:mm:ss Z", Locale.ENGLISH);

    private String formatInternalDate(OffsetDateTime date) {
        return date.format(INTERNAL_DATE_FORMAT);
    }

    private Set<String> parseFetchItems(String str) {
        Set<String> items = new LinkedHashSet<String>();
        str = str.trim();

        String upper = str.toUpperCase(Locale.ENGLISH);
        if (upper.equals("ALL")) {
            items.add("FLAGS");
            items.add("INTERNALDATE");
            items.add("RFC822.SIZE");
            items.add("ENVELOPE");
            return items;
        } else if (upper.equals("FAST")) {
            items.add("FLAGS");
            items.add("INTERNALDATE");
            items.add("RFC822.SIZE");
            return items;
        } else if (upper.equals("FULL")) {
            items.add("FLAGS");
            items.add("INTERNALDATE");
            items.add("RFC822.SIZE");
            items.add("ENVELOPE");
            items.add("BODY");
            return items;
        }

        if (str.startsWith("(") && str.endsWith(")")) {
            str = str.substring(1, str.length() - 1).trim();
        }

        int i = 0;
        while (i < str.length()) {
            while (i < str.length() && str.charAt(i) == ' ') {
                i++;
            }
            if (i >= str.length()) {
                break;
            }

            int start = i;
            String remaining = str.substring(i)
                    .toUpperCase(Locale.ENGLISH);
            if (remaining.startsWith("BODY[")
                    || remaining.startsWith("BODY.PEEK[")) {
                int bracketStart = str.indexOf('[', i);
                int depth = 1;
                int j = bracketStart + 1;
                while (j < str.length() && depth > 0) {
                    char c = str.charAt(j);
                    if (c == '[') {
                        depth++;
                    } else if (c == ']') {
                        depth--;
                    }
                    j++;
                }
                if (j < str.length() && str.charAt(j) == '<') {
                    int gt = str.indexOf('>', j);
                    if (gt > 0) {
                        j = gt + 1;
                    }
                }
                items.add(str.substring(start, j));
                i = j;
            } else {
                while (i < str.length() && str.charAt(i) != ' ') {
                    i++;
                }
                String token = str.substring(start, i);
                items.add(token);
                if (token.equalsIgnoreCase("PREVIEW")) {
                    // RFC 8970: PREVIEW may carry the modifier (LAZY)
                    int next = i;
                    while (next < str.length() && str.charAt(next) == ' ') {
                        next++;
                    }
                    if (str.regionMatches(true, next, "(LAZY)", 0, 6)) {
                        i = next + 6;
                    }
                }
            }
        }

        for (String item : items) {
            if (!isKnownFetchItem(item)) {
                return null;
            }
        }
        return items;
    }

    private static boolean isKnownFetchItem(String item) {
        String upper = item.toUpperCase(Locale.ENGLISH);
        if (upper.startsWith("BODY[") || upper.startsWith("BODY.PEEK[")
                || upper.startsWith("BINARY[")
                || upper.startsWith("BINARY.PEEK[")
                || upper.startsWith("BINARY.SIZE[")) {
            return upper.indexOf(']') > 0;
        }
        return upper.equals("FLAGS") || upper.equals("UID")
                || upper.equals("INTERNALDATE") || upper.equals("ENVELOPE")
                || upper.equals("BODY") || upper.equals("BODYSTRUCTURE")
                || upper.equals("RFC822") || upper.equals("RFC822.SIZE")
                || upper.equals("RFC822.HEADER")
                || upper.equals("RFC822.TEXT") || upper.equals("MODSEQ")
                || upper.equals("EMAILID") || upper.equals("THREADID")
                || upper.equals("PREVIEW");
    }

    private boolean fetchNeedsSeen(Set<String> fetchItems) {
        for (String item : fetchItems) {
            String upper = item.toUpperCase(Locale.ENGLISH);
            if (upper.equals("RFC822")
                    || upper.equals("RFC822.TEXT")
                    || (upper.startsWith("BODY[")
                        && !upper.startsWith("BODY.PEEK["))
                    || upper.startsWith("BINARY[")) {
                return true;
            }
        }
        return false;
    }

    private boolean containsFetchItem(Set<String> fetchItems,
            String target) {
        String targetUpper = target.toUpperCase(Locale.ENGLISH);
        for (String item : fetchItems) {
            if (item.toUpperCase(Locale.ENGLISH).equals(targetUpper)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the full message content into a byte array.
     * Uses a pre-sized array when message size is known to avoid
     * ByteArrayOutputStream growth and extra copying.
     *
     * <p><strong>Must only be called from a StorageExecutor worker</strong>
     * (or equivalent non-loop thread). SelectorLoop code must use bytes
     * prepared by {@link #prepareFetchContent}.
     */
    private byte[] loadMessageContentBytes(Mailbox mailbox, int msgNum)
            throws IOException {
        MessageDescriptor desc = mailbox.getMessage(msgNum);
        long size = (desc != null) ? desc.getSize() : -1;

        try (ReadableByteChannel channel = pullChannel(mailbox, msgNum)) {
            if (size >= 0 && size <= Integer.MAX_VALUE) {
                byte[] data = new byte[(int) size];
                ByteBuffer buf = ByteBufferPool.acquire(8192);
                try {
                    int pos = 0;
                    while (pos < data.length) {
                        buf.clear();
                        int n = channel.read(buf);
                        if (n == -1) {
                            break;
                        }
                        buf.flip();
                        int toCopy = Math.min(buf.remaining(), data.length - pos);
                        buf.get(data, pos, toCopy);
                        pos += toCopy;
                    }
                    return data;
                } finally {
                    ByteBufferPool.release(buf);
                }
            }

            // Fallback when size unknown: use ByteArrayOutputStream
            ByteArrayOutputStream bos = new ByteArrayOutputStream(
                    size > 0 ? (int) Math.min(size, 65536) : 8192);
            ByteBuffer buf = ByteBufferPool.acquire(8192);
            try {
                while (channel.read(buf) != -1) {
                    buf.flip();
                    byte[] chunk = new byte[buf.remaining()];
                    buf.get(chunk);
                    bos.write(chunk);
                    buf.clear();
                }
                return bos.toByteArray();
            } finally {
                ByteBufferPool.release(buf);
            }
        }
    }

    /**
     * Reads a message up to and including the blank line that ends its
     * header, and no further, so a header is answered without holding the
     * body in memory.
     *
     * <p><strong>Must only be called from a StorageExecutor worker.</strong>
     */
    private byte[] loadMessageHeaderBytes(Mailbox mailbox, int msgNum)
            throws IOException {
        try (ReadableByteChannel channel = pullChannel(mailbox, msgNum)) {
            return readHeader(channel, MAX_HEADER_BYTES);
        }
    }

    /** The most header read to find where the body starts. */
    private static final int MAX_HEADER_BYTES = 4 * 1024 * 1024;

    /**
     * Opens a message for a reader that pulls its input, such as the MIME
     * parser. It waits for each read, so call it only from a storage thread.
     */
    private static ReadableByteChannel pullChannel(Mailbox mailbox, int msgNum)
            throws IOException {
        return mailbox.openAsyncContent(msgNum).asChannel();
    }

    /**
     * Reads a message up to and including the blank line that ends its
     * header, or to its end if it has none, and no further.
     *
     * @param channel the message content
     * @param cap the most header to read
     * @return the header bytes
     * @throws IOException on a read failure, or when the header is longer
     *         than the cap
     */
    static byte[] readHeader(ReadableByteChannel channel, int cap)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        ByteBuffer buf = ByteBuffer.allocate(8192);
        int state = 1; // 1 at the start of a line, 2 after a CR there
        while (channel.read(buf) != -1) {
            buf.flip();
            while (buf.hasRemaining()) {
                byte b = buf.get();
                out.write(b);
                if (b == '\n') {
                    if (state == 1 || state == 2) {
                        return out.toByteArray();
                    }
                    state = 1;
                } else if (b == '\r' && state == 1) {
                    state = 2;
                } else {
                    state = 0;
                }
                if (out.size() > cap) {
                    throw new IOException("message header too large");
                }
            }
            buf.clear();
        }
        return out.toByteArray();
    }

    private static boolean containsIgnoreCase(Set<String> items, String name) {
        for (String item : items) {
            if (item.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    // Single-slot memoization for findHeaderBodySplit: a combined FETCH
    // (e.g. "BODY[HEADER] BODY[TEXT] BODY[HEADER.FIELDS (...)]", a
    // common client summary-fetch pattern) calls extractHeaders/
    // extractBody/extractHeaderFields(Not) several times in a row for
    // the very same message -- appendFetchResponse's fetchItems loop
    // passes the same contentBytes array reference to every item in
    // that loop. Caching by reference identity (safe: this handler
    // processes one connection's requests sequentially, and a genuinely
    // different message is always a different array) turns what used
    // to be an O(message length) re-scan per FETCH item into one scan
    // per message.
    /** Parsed sections of the message whose FETCH response is being built. */
    private Map<String, MimeSectionExtractor.Result> fetchSections;

    /** Computed structure of the message being answered, or null. */
    private MimeSectionExtractor.Structure fetchStructure;

    private byte[] headerBodySplitCacheMessage;
    private int headerBodySplitCacheIndex = -1;

    private int findHeaderBodySplit(byte[] message) {
        if (message == headerBodySplitCacheMessage) {
            return headerBodySplitCacheIndex;
        }
        int split = -1;
        for (int i = 0; i < message.length - 3; i++) {
            if (message[i] == '\r' && message[i + 1] == '\n'
                    && message[i + 2] == '\r'
                    && message[i + 3] == '\n') {
                split = i + 4;
                break;
            }
        }
        headerBodySplitCacheMessage = message;
        headerBodySplitCacheIndex = split;
        return split;
    }

    private byte[] extractHeaders(byte[] message) {
        int split = findHeaderBodySplit(message);
        if (split < 0) {
            return message;
        }
        byte[] headers = new byte[split];
        System.arraycopy(message, 0, headers, 0, split);
        return headers;
    }

    private byte[] extractBody(byte[] message) {
        int split = findHeaderBodySplit(message);
        if (split < 0) {
            return new byte[0];
        }
        byte[] body = new byte[message.length - split];
        System.arraycopy(message, split, body, 0, body.length);
        return body;
    }

    private byte[] extractHeaderFields(byte[] message,
            Set<String> fieldNames) {
        byte[] headerBlock = extractHeaders(message);
        String headerStr = new String(headerBlock, US_ASCII);
        StringBuilder result = new StringBuilder();

        int lineStart = 0;
        boolean includeThisHeader = false;
        while (lineStart < headerStr.length()) {
            int lineEnd = headerStr.indexOf("\r\n", lineStart);
            if (lineEnd < 0) {
                lineEnd = headerStr.length();
            }
            String line = headerStr.substring(lineStart, lineEnd);
            if (line.isEmpty()) {
                break;
            }

            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                if (includeThisHeader) {
                    result.append(line).append("\r\n");
                }
            } else {
                int colonIdx = line.indexOf(':');
                includeThisHeader = false;
                if (colonIdx > 0) {
                    String fieldName = line.substring(0, colonIdx)
                            .trim();
                    for (String name : fieldNames) {
                        if (name.equalsIgnoreCase(fieldName)) {
                            includeThisHeader = true;
                            break;
                        }
                    }
                }
                if (includeThisHeader) {
                    result.append(line).append("\r\n");
                }
            }
            lineStart = lineEnd + 2;
        }
        result.append("\r\n");
        return result.toString().getBytes(US_ASCII);
    }

    private byte[] extractHeaderFieldsNot(byte[] message,
            Set<String> fieldNames) {
        byte[] headerBlock = extractHeaders(message);
        String headerStr = new String(headerBlock, US_ASCII);
        StringBuilder result = new StringBuilder();

        int lineStart = 0;
        boolean includeThisHeader = true;
        while (lineStart < headerStr.length()) {
            int lineEnd = headerStr.indexOf("\r\n", lineStart);
            if (lineEnd < 0) {
                lineEnd = headerStr.length();
            }
            String line = headerStr.substring(lineStart, lineEnd);
            if (line.isEmpty()) {
                break;
            }

            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                if (includeThisHeader) {
                    result.append(line).append("\r\n");
                }
            } else {
                int colonIdx = line.indexOf(':');
                includeThisHeader = true;
                if (colonIdx > 0) {
                    String fieldName = line.substring(0, colonIdx)
                            .trim();
                    for (String name : fieldNames) {
                        if (name.equalsIgnoreCase(fieldName)) {
                            includeThisHeader = false;
                            break;
                        }
                    }
                }
                if (includeThisHeader) {
                    result.append(line).append("\r\n");
                }
            }
            lineStart = lineEnd + 2;
        }
        result.append("\r\n");
        return result.toString().getBytes(US_ASCII);
    }

    private Set<String> parseHeaderFieldNames(String spec) {
        Set<String> names = new LinkedHashSet<String>();
        spec = spec.trim();
        if (spec.startsWith("(") && spec.endsWith(")")) {
            spec = spec.substring(1, spec.length() - 1);
        }
        StringTokenizer tok = new StringTokenizer(spec);
        while (tok.hasMoreTokens()) {
            names.add(tok.nextToken());
        }
        return names;
    }

    private Set<Flag> parseFlagList(String str) {
        str = str.trim();
        if (str.startsWith("(") && str.endsWith(")")) {
            str = str.substring(1, str.length() - 1).trim();
        }
        if (str.isEmpty()) {
            return EnumSet.noneOf(Flag.class);
        }
        Set<Flag> flags = EnumSet.noneOf(Flag.class);
        StringTokenizer tok = new StringTokenizer(str);
        while (tok.hasMoreTokens()) {
            String token = tok.nextToken();
            Flag flag = Flag.fromImapAtom(token);
            if (flag != null) {
                flags.add(flag);
            }
        }
        return flags;
    }

    private String formatEnvelopeFromDescriptor(
            ImapMessageDescriptor.Envelope env) {
        StringBuilder sb = new StringBuilder();
        sb.append('(');
        appendNilOrQuoted(sb, env.getDate() != null
                ? formatInternalDate(env.getDate()) : null);
        sb.append(' ');
        appendNilOrQuoted(sb, env.getSubject());
        sb.append(' ');
        appendAddressList(sb, env.getFrom());
        sb.append(' ');
        appendAddressList(sb, env.getSender());
        sb.append(' ');
        appendAddressList(sb, env.getReplyTo());
        sb.append(' ');
        appendAddressList(sb, env.getTo());
        sb.append(' ');
        appendAddressList(sb, env.getCc());
        sb.append(' ');
        appendAddressList(sb, env.getBcc());
        sb.append(' ');
        appendNilOrQuoted(sb, env.getInReplyTo());
        sb.append(' ');
        appendNilOrQuoted(sb, env.getMessageId());
        sb.append(')');
        return sb.toString();
    }

    private String formatEnvelopeFromHeaders(String headers) {
        String date = extractHeaderValue(headers, "Date");
        String subject = extractHeaderValue(headers, "Subject");
        String from = extractHeaderValue(headers, "From");
        String sender = extractHeaderValue(headers, "Sender");
        String replyTo = extractHeaderValue(headers, "Reply-To");
        String to = extractHeaderValue(headers, "To");
        String cc = extractHeaderValue(headers, "Cc");
        String bcc = extractHeaderValue(headers, "Bcc");
        String inReplyTo = extractHeaderValue(headers, "In-Reply-To");
        String messageId = extractHeaderValue(headers, "Message-Id");

        if (sender == null) {
            sender = from;
        }
        if (replyTo == null) {
            replyTo = from;
        }

        StringBuilder sb = new StringBuilder();
        sb.append('(');
        appendNilOrQuoted(sb, date);
        sb.append(' ');
        appendNilOrQuoted(sb, subject);
        sb.append(' ');
        appendAddressFromHeader(sb, from);
        sb.append(' ');
        appendAddressFromHeader(sb, sender);
        sb.append(' ');
        appendAddressFromHeader(sb, replyTo);
        sb.append(' ');
        appendAddressFromHeader(sb, to);
        sb.append(' ');
        appendAddressFromHeader(sb, cc);
        sb.append(' ');
        appendAddressFromHeader(sb, bcc);
        sb.append(' ');
        appendNilOrQuoted(sb, inReplyTo);
        sb.append(' ');
        appendNilOrQuoted(sb, messageId);
        sb.append(')');
        return sb.toString();
    }

    private String extractHeaderValue(String headers, String name) {
        String nameLower = name.toLowerCase(Locale.ENGLISH);
        int lineStart = 0;
        while (lineStart < headers.length()) {
            int lineEnd = headers.indexOf("\r\n", lineStart);
            if (lineEnd < 0) {
                lineEnd = headers.length();
            }
            String line = headers.substring(lineStart, lineEnd);
            if (line.isEmpty()) {
                break;
            }
            int colonIdx = line.indexOf(':');
            if (colonIdx > 0) {
                String fieldName = line.substring(0, colonIdx).trim()
                        .toLowerCase(Locale.ENGLISH);
                if (fieldName.equals(nameLower)) {
                    StringBuilder value = new StringBuilder(
                            line.substring(colonIdx + 1).trim());
                    int nextLine = lineEnd + 2;
                    while (nextLine < headers.length()) {
                        int nextEnd = headers.indexOf("\r\n",
                                nextLine);
                        if (nextEnd < 0) {
                            nextEnd = headers.length();
                        }
                        String cont = headers.substring(
                                nextLine, nextEnd);
                        if (cont.isEmpty()
                                || (cont.charAt(0) != ' '
                                    && cont.charAt(0) != '\t')) {
                            break;
                        }
                        value.append(' ').append(cont.trim());
                        nextLine = nextEnd + 2;
                    }
                    return value.toString();
                }
            }
            lineStart = lineEnd + 2;
        }
        return null;
    }

    /**
     * Appends a string as NIL or an IMAP quoted string. A quoted string
     * cannot hold CR, LF or NUL (RFC 9051 section 4.3), and what is quoted
     * here comes from message headers and clients, so each is replaced by a
     * space: left in, a header could end the line and begin another that
     * the client would take for the server's own.
     */
    private void appendNilOrQuoted(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("NIL");
        } else {
            sb.append('"');
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\r' || c == '\n' || c == 0) {
                    c = ' ';
                } else if (c == '"' || c == '\\') {
                    sb.append('\\');
                }
                sb.append(c);
            }
            sb.append('"');
        }
    }

    /**
     * The line as it may be logged: passwords and SASL responses are
     * replaced by a marker, since the most detailed log level would
     * otherwise write them in the clear.
     */
    private String loggableLine(String line) {
        if (authState != AuthState.NONE) {
            return "<hidden>";
        }
        int tagEnd = line.indexOf(' ');
        if (tagEnd < 0) {
            return line;
        }
        int commandEnd = line.indexOf(' ', tagEnd + 1);
        String command = commandEnd < 0 ? line.substring(tagEnd + 1)
                : line.substring(tagEnd + 1, commandEnd);
        if (command.equalsIgnoreCase("LOGIN")) {
            return commandEnd < 0 ? line : line.substring(0, commandEnd) + " <hidden>";
        }
        if (command.equalsIgnoreCase("AUTHENTICATE") && commandEnd >= 0) {
            // keep the mechanism; the initial response that may follow it
            // is a secret
            int mechanismEnd = line.indexOf(' ', commandEnd + 1);
            return mechanismEnd < 0 ? line
                    : line.substring(0, mechanismEnd) + " <hidden>";
        }
        return line;
    }

    private void appendAddressList(StringBuilder sb,
            ImapMessageDescriptor.Address[] addrs) {
        if (addrs == null || addrs.length == 0) {
            sb.append("NIL");
            return;
        }
        sb.append('(');
        for (int i = 0; i < addrs.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append('(');
            appendNilOrQuoted(sb, addrs[i].getName());
            sb.append(' ');
            appendNilOrQuoted(sb, addrs[i].getRoute());
            sb.append(' ');
            appendNilOrQuoted(sb, addrs[i].getMailbox());
            sb.append(' ');
            appendNilOrQuoted(sb, addrs[i].getHost());
            sb.append(')');
        }
        sb.append(')');
    }

    private void appendAddressFromHeader(StringBuilder sb,
            String headerValue) {
        if (headerValue == null || headerValue.isEmpty()) {
            sb.append("NIL");
            return;
        }

        sb.append("((");
        int angleOpen = headerValue.indexOf('<');
        if (angleOpen >= 0) {
            int angleClose = headerValue.indexOf('>', angleOpen);
            String displayName = headerValue.substring(0, angleOpen)
                    .trim();
            if (displayName.startsWith("\"")
                    && displayName.endsWith("\"")) {
                displayName = displayName.substring(1,
                        displayName.length() - 1);
            }
            String addr = (angleClose > angleOpen + 1)
                    ? headerValue.substring(angleOpen + 1, angleClose)
                    : "";
            int atIdx = addr.indexOf('@');
            String mailbox = (atIdx > 0)
                    ? addr.substring(0, atIdx) : addr;
            String host = (atIdx > 0)
                    ? addr.substring(atIdx + 1) : "";
            appendNilOrQuoted(sb,
                    displayName.isEmpty() ? null : displayName);
            sb.append(" NIL ");
            appendNilOrQuoted(sb, mailbox);
            sb.append(' ');
            appendNilOrQuoted(sb, host);
        } else {
            int atIdx = headerValue.indexOf('@');
            String mailbox = (atIdx > 0)
                    ? headerValue.substring(0, atIdx).trim()
                    : headerValue.trim();
            String host = (atIdx > 0)
                    ? headerValue.substring(atIdx + 1).trim() : "";
            sb.append("NIL NIL ");
            appendNilOrQuoted(sb, mailbox);
            sb.append(' ');
            appendNilOrQuoted(sb, host);
        }
        sb.append("))");
    }

    private String formatBodyStructureFromDescriptor(
            ImapMessageDescriptor.BodyStructure bs,
            boolean extensible) {
        StringBuilder sb = new StringBuilder();
        formatBodyStructurePart(sb, bs, extensible);
        return sb.toString();
    }

    private void formatBodyStructurePart(StringBuilder sb,
            ImapMessageDescriptor.BodyStructure bs,
            boolean extensible) {
        ImapMessageDescriptor.BodyStructure[] parts = bs.getParts();
        if (parts != null && parts.length > 0) {
            sb.append('(');
            for (int i = 0; i < parts.length; i++) {
                formatBodyStructurePart(sb, parts[i], extensible);
            }
            sb.append(' ');
            appendNilOrQuoted(sb, bs.getSubtype());
            if (extensible) {
                sb.append(' ');
                formatBodyParams(sb, bs.getParameters());
                sb.append(" NIL NIL");
            }
            sb.append(')');
        } else {
            sb.append('(');
            appendNilOrQuoted(sb, bs.getType());
            sb.append(' ');
            appendNilOrQuoted(sb, bs.getSubtype());
            sb.append(' ');
            formatBodyParams(sb, bs.getParameters());
            sb.append(' ');
            appendNilOrQuoted(sb, bs.getContentId());
            sb.append(' ');
            appendNilOrQuoted(sb, bs.getDescription());
            sb.append(' ');
            appendNilOrQuoted(sb,
                    bs.getEncoding() != null
                            ? bs.getEncoding() : "7BIT");
            sb.append(' ').append(bs.getSize());

            if ("text".equalsIgnoreCase(bs.getType())) {
                sb.append(' ').append(bs.getLines());
            }

            if (extensible) {
                sb.append(' ');
                appendNilOrQuoted(sb, bs.getMd5());
                sb.append(' ');
                if (bs.getDisposition() != null) {
                    sb.append('(');
                    appendNilOrQuoted(sb, bs.getDisposition());
                    sb.append(' ');
                    formatBodyParams(sb,
                            bs.getDispositionParameters());
                    sb.append(')');
                } else {
                    sb.append("NIL");
                }
                sb.append(' ');
                String[] lang = bs.getLanguage();
                if (lang != null && lang.length > 0) {
                    if (lang.length == 1) {
                        appendNilOrQuoted(sb, lang[0]);
                    } else {
                        sb.append('(');
                        for (int i = 0; i < lang.length; i++) {
                            if (i > 0) {
                                sb.append(' ');
                            }
                            appendNilOrQuoted(sb, lang[i]);
                        }
                        sb.append(')');
                    }
                } else {
                    sb.append("NIL");
                }
                sb.append(' ');
                appendNilOrQuoted(sb, bs.getLocation());
            }
            sb.append(')');
        }
    }

    private void formatBodyParams(StringBuilder sb,
            Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            sb.append("NIL");
            return;
        }
        sb.append('(');
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                sb.append(' ');
            }
            first = false;
            appendNilOrQuoted(sb, entry.getKey());
            sb.append(' ');
            appendNilOrQuoted(sb, entry.getValue());
        }
        sb.append(')');
    }

    // -- Helpers --

    // RFC 9051 section 7.5: send untagged EXPUNGE for removed messages,
    // then update EXISTS if the count changed.
    // RFC 7162: use VANISHED instead of EXPUNGE when QRESYNC active.
    private void sendMailboxUpdates() throws IOException {
        if (selectedMailbox == null) {
            return;
        }
        int currentCount = selectedMailbox.getMessageCount();
        List<String> currentUIDs = snapshotUIDs(selectedMailbox,
                currentCount);

        // What the client holds is the messages of the last report, in
        // order, then any new ones. Those no longer in the mailbox are
        // expunged, whatever has been added since, so the numbers the client
        // uses stay those of the messages it means.
        int reportedCount = lastReportedExists;
        if (lastReportedUIDs != null) {
            Set<String> present = new HashSet<String>(currentUIDs);
            StringBuilder vanished = new StringBuilder();
            int removed = 0;
            for (int oldIdx = lastReportedUIDs.size() - 1; oldIdx >= 0; oldIdx--) {
                String id = lastReportedUIDs.get(oldIdx);
                if (present.contains(id)) {
                    continue;
                }
                removed++;
                if (qresyncEnabled) {
                    // QRESYNC (RFC 7162): VANISHED with the UIDs removed
                    if (vanished.length() > 0) {
                        vanished.append(',');
                    }
                    vanished.append(id);
                } else {
                    // Descending, so each number is still right when it is
                    // used: removing a message does not move those before it
                    sendUntagged((oldIdx + 1) + " EXPUNGE");
                }
            }
            if (vanished.length() > 0) {
                sendUntagged("VANISHED " + vanished);
            }
            reportedCount = lastReportedUIDs.size() - removed;
        }

        if (currentCount != reportedCount || currentCount != lastReportedExists) {
            sendUntagged(currentCount + " EXISTS");
        }
        lastReportedExists = currentCount;
        lastReportedUIDs = currentUIDs;
    }

    private List<String> snapshotUIDs(Mailbox mailbox, int count) {
        List<String> uids = new ArrayList<String>(count);
        try {
            for (int i = 1; i <= count; i++) {
                uids.add(String.valueOf(mailbox.getUid(i)));
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.error_snapshotting_uids"), e);
        }
        return uids;
    }

    private String parseMailboxName(String arg) {
        if (arg == null || arg.isEmpty()) {
            return null;
        }
        arg = arg.trim();
        if (arg.startsWith("\"")) {
            return unquoteMailboxName(arg);
        }
        return arg;
    }

    /**
     * Decodes a quoted-string mailbox name (RFC 9051 section 4.3): the
     * backslash escapes a quote or another backslash. Returns null when the
     * string is not properly terminated.
     */
    private static String unquoteMailboxName(String quoted) {
        int end = quoted.length() - 1;
        if (end < 1 || quoted.charAt(end) != '"') {
            return null;
        }
        StringBuilder sb = new StringBuilder(end);
        for (int i = 1; i < end; i++) {
            char c = quoted.charAt(i);
            if (c == '\\' && i + 1 < end) {
                i++;
                c = quoted.charAt(i);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private String[] parseQuotedStrings(String args, int count) {
        List<String> result = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        boolean wasQuoted = false;
        boolean escaped = false;

        for (int i = 0; i < args.length() && result.size() < count; i++) {
            char c = args.charAt(i);

            if (escaped) {
                current.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                if (inQuote) {
                    result.add(current.toString());
                    current.setLength(0);
                    wasQuoted = false;
                } else {
                    wasQuoted = true;
                }
                inQuote = !inQuote;
            } else if (c == ' ' && !inQuote) {
                if (current.length() > 0 || wasQuoted) {
                    result.add(current.toString());
                    current.setLength(0);
                    wasQuoted = false;
                }
            } else {
                current.append(c);
            }
        }

        if (current.length() > 0 || wasQuoted) {
            result.add(current.toString());
        }

        return result.isEmpty() ? null : result.toArray(new String[0]);
    }

    String quoteMailboxName(String name) {
        name = stripControlChars(name);
        if (name.contains(" ") || name.contains("\"") || name.contains("\\")) {
            return "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"")
                    + "\"";
        }
        return name;
    }

    private static String stripControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                StringBuilder sb = new StringBuilder(s.length());
                sb.append(s, 0, i);
                for (int j = i + 1; j < s.length(); j++) {
                    c = s.charAt(j);
                    if (c >= 0x20 && c != 0x7f) {
                        sb.append(c);
                    }
                }
                return sb.toString();
            }
        }
        return s;
    }

    private String formatFlags(Set<Flag> flags) {
        if (flags == null || flags.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Flag flag : flags) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(flag.getImapAtom());
        }
        return sb.toString();
    }

    // -- Response methods (RFC 9051 section 7) --

    // RFC 9051 section 7.1 - untagged server data/status
    private void sendUntagged(String response) throws IOException {
        sendLine("* " + response);
    }

    private void sendTaggedOk(String tag, String message) throws IOException {
        sendLine(tag + " OK " + message);
    }

    private void sendTaggedNo(String tag, String message) throws IOException {
        sendLine(tag + " NO " + message);
    }

    private void sendTaggedBad(String tag, String message) throws IOException {
        sendLine(tag + " BAD " + message);
    }

    // RFC 9051 section 7.5 - continuation request ("+ ...")
    private void sendContinuation(String text) throws IOException {
        sendLine("+ " + text);
    }

    private void sendLine(String line) throws IOException {
        line = withoutLineBreaks(line);
        Charset wireCs = utf8AcceptEnabled ? UTF_8 : US_ASCII;
        byte[] bytes = (line + CRLF).getBytes(wireCs);
        if (deflateLayer != null) {
            bytes = deflateLayer.compressAndFlush(bytes);
        }
        endpoint.send(ByteBuffer.wrap(bytes));
    }

    /**
     * Returns the line with any CR, LF or NUL in it replaced by a space. A
     * line is sent whole and ended by this method, so none can belong in
     * it; one that did get into a reply, as part of a command name or a
     * value taken from a message, would end the line early and begin
     * another that the client would take as the server's own.
     */
    private static String withoutLineBreaks(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) {
                char[] chars = line.toCharArray();
                for (int j = i; j < chars.length; j++) {
                    if (chars[j] == '\r' || chars[j] == '\n' || chars[j] == 0) {
                        chars[j] = ' ';
                    }
                }
                return new String(chars);
            }
        }
        return line;
    }

    // -- State inner classes --

    private class ConnectedStateImpl implements ConnectedState {

        @Override
        public void acceptConnection(String greeting,
                NotAuthenticatedHandler handler) {
            notAuthenticatedHandler = handler;
            try {
                sendUntagged("OK [CAPABILITY " + getAdvertisedCapabilities()
                        + "] " + greeting);
            } catch (IOException e) {
                events().warn("warn.failed_send_greeting").thrown(e).emit();
                closeEndpoint();
            }
        }

        @Override
        public void acceptPreauth(String greeting, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            state = ImapState.AUTHENTICATED;
            try {
                sendUntagged("PREAUTH [CAPABILITY "
                        + getAdvertisedCapabilities() + "] " + greeting);
            } catch (IOException e) {
                events().warn("warn.failed_send_preauth_greeting").thrown(e).emit();
                closeEndpoint();
            }
        }

        @Override
        public void rejectConnection() {
            rejectConnection(L10N.getString("imap.connection_rejected"));
        }

        @Override
        public void rejectConnection(String message) {
            try {
                sendUntagged("BYE " + message);
            } catch (IOException e) {
                events().warn("warn.failed_send_bye").thrown(e).emit();
            }
            closeEndpoint();
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class AuthenticateStateImpl implements AuthenticateState {
        private final String tag;
        private final String mechanism;
        private final Runnable onSuccess;

        AuthenticateStateImpl(String tag, String mechanism,
                Runnable onSuccess) {
            this.tag = tag;
            this.mechanism = mechanism;
            this.onSuccess = onSuccess;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            final String user = authenticatedUser;
            final String mech = mechanism;
            final String responseTag = tag;
            final Runnable success = onSuccess;
            submitOpenMailStore(user, mech, responseTag, new Runnable() {
                @Override
                public void run() {
                    try {
                        if (success != null) {
                            success.run();
                        } else {
                            sendTaggedOk(responseTag, "[CAPABILITY "
                                    + getAdvertisedCapabilities() + "] "
                                    + L10N.getString("imap.auth_complete"));
                        }
                    } catch (IOException e) {
                        events().warn("warn.failed_send_auth_ok").thrown(e).emit();
                    } finally {
                        resetAuthState();
                    }
                }
            });
        }

        @Override
        public void accept(MailboxStore newStore, AuthenticatedHandler handler) {
            accept(L10N.getString("imap.auth_complete"), newStore, handler);
        }

        @Override
        public void accept(String message, MailboxStore newStore,
                AuthenticatedHandler handler) {
            store = newStore;
            authenticatedHandler = handler;
            state = ImapState.AUTHENTICATED;
            startAuthenticatedSpan(authenticatedUser, mechanism);
            resetAuthState();
            try {
                sendTaggedOk(tag, "[CAPABILITY " + getAdvertisedCapabilities()
                        + "] " + message);
            } catch (IOException e) {
                events().warn("warn.failed_send_auth_ok").thrown(e).emit();
            }
        }

        @Override
        public void reject(String message, NotAuthenticatedHandler handler) {
            notAuthenticatedHandler = handler;
            addSessionEvent("AUTH_REJECTED");
            resetAuthState();
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_auth_rejected").thrown(e).emit();
            }
        }

        @Override
        public void rejectAndClose(String message) {
            addSessionEvent("AUTH_REJECTED_CLOSE");
            resetAuthState();
            try {
                sendUntagged("BYE " + message);
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_auth_rejected").thrown(e).emit();
            }
            closeEndpoint();
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class SelectStateImpl implements SelectState {
        private final String tag;
        private final String mailboxName;
        private final boolean readOnly;
        private final long qresyncUidValidity;
        private final long qresyncModSeq;
        private final String qresyncKnownUids;

        SelectStateImpl(String tag, String mailboxName, boolean readOnly,
                long qresyncUidValidity, long qresyncModSeq,
                String qresyncKnownUids) {
            this.tag = tag;
            this.mailboxName = mailboxName;
            this.readOnly = readOnly;
            this.qresyncUidValidity = qresyncUidValidity;
            this.qresyncModSeq = qresyncModSeq;
            this.qresyncKnownUids = qresyncKnownUids;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            executeSelect(tag, mailboxName, readOnly, qresyncUidValidity,
                    qresyncModSeq, qresyncKnownUids);
        }

        @Override
        public void selectOk(Mailbox mailbox, boolean readOnly, Set<Flag> flags,
                Set<Flag> permanentFlags, int exists, int recent,
                long uidValidity, long uidNext, SelectedHandler handler) {
            selectedMailbox = mailbox;
            selectedHandler = handler;
            selectedReadOnly = readOnly;
            state = ImapState.SELECTED;
            addSessionAttribute("imap.mailbox", mailbox.getName());
            addSessionAttribute("imap.mailbox.readonly", readOnly);
            addSessionEvent(readOnly ? "EXAMINE" : "SELECT");
            try {
                sendUntagged(exists + " EXISTS");
                sendUntagged(recent + " RECENT");
                sendUntagged("FLAGS (" + formatFlags(flags) + ")");
                sendUntagged("OK [PERMANENTFLAGS ("
                        + formatFlags(permanentFlags) + ")]");
                sendUntagged("OK [UIDVALIDITY " + uidValidity + "]");
                sendUntagged("OK [UIDNEXT " + uidNext + "]");
                if (condstoreEnabled) {
                    try {
                        long highestModSeq =
                                mailbox.getHighestModSeq();
                        if (highestModSeq > 0) {
                            sendUntagged("OK [HIGHESTMODSEQ "
                                    + highestModSeq + "]");
                        }
                    } catch (IOException ignored) {
                        // MODSEQ not available
                    }
                }
                String accessMode = readOnly ? "[READ-ONLY]" : "[READ-WRITE]";
                sendTaggedOk(tag, accessMode + " "
                        + L10N.getString("imap.select_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_select_response").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_select_no").thrown(e).emit();
            }
        }

        @Override
        public void accessDenied(String message, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_select_access_denied").thrown(e).emit();
            }
        }

        @Override
        public void no(String message, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_select_no").thrown(e).emit();
            }
        }

        @Override
        public void selectOk(Mailbox mailbox, boolean readOnly, Set<Flag> flags,
                SelectedHandler handler) {
            try {
                Set<Flag> permanentFlags = mailbox.getPermanentFlags();
                int exists = mailbox.getMessageCount();
                int recent = 0;
                long uidValidity = mailbox.getUidValidity();
                long uidNext = mailbox.getUidNext();
                selectOk(mailbox, readOnly, flags, permanentFlags, exists,
                        recent, uidValidity, uidNext, handler);
            } catch (IOException e) {
                events().warn("warn.failed_query_mailbox_for_select").thrown(e).emit();
                selectFailed("Cannot query mailbox", authenticatedHandler);
            }
        }

        @Override
        public void selectFailed(String message, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_select_failed").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class FetchStateImpl implements FetchState {
        private final String tag;
        private final MessageSet seqSet;
        private final Set<String> fetchItems;
        private final boolean uid;

        FetchStateImpl(String tag, MessageSet seqSet,
                Set<String> fetchItems, boolean uid) {
            this.tag = tag;
            this.seqSet = seqSet;
            this.fetchItems = fetchItems;
            this.uid = uid;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeFetch(tag, selectedMailbox, seqSet,
                        fetchItems, uid);
            } catch (IOException e) {
                events().warn("warn.failed_execute_fetch").thrown(e).emit();
                try {
                    sendTaggedNo(tag,
                            L10N.getString("imap.err.internal_error"));
                } catch (IOException e2) {
                    events().warn("warn.failed_send_fetch_error").thrown(e2).emit();
                }
            }
        }

        @Override
        public void deny(String message, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_fetch_denied").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class StoreStateImpl implements StoreState {
        private final String tag;
        private final MessageSet seqSet;
        private final StoreAction action;
        private final Set<Flag> flags;
        private final boolean silent;
        private final boolean uid;
        private final long unchangedSince;

        StoreStateImpl(String tag, MessageSet seqSet, StoreAction action,
                Set<Flag> flags, boolean silent, boolean uid,
                long unchangedSince) {
            this.tag = tag;
            this.seqSet = seqSet;
            this.action = action;
            this.flags = flags;
            this.silent = silent;
            this.uid = uid;
            this.unchangedSince = unchangedSince;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeStore(tag, selectedMailbox, seqSet, action, flags,
                        silent, uid, unchangedSince);
            } catch (IOException e) {
                events().warn("warn.failed_execute_store").thrown(e).emit();
                sendTaggedNoQuietly(tag, "imap.err.internal_error");
            }
        }

        @Override
        public void flagsUpdated(int sequenceNumber, Set<Flag> flags) {
            try {
                sendUntagged(sequenceNumber + " FETCH (FLAGS ("
                        + formatFlags(flags) + "))");
            } catch (IOException e) {
                events().warn("warn.failed_send_store_fetch_response").thrown(e).emit();
            }
        }

        @Override
        public void storeComplete(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.store_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_store_ok").thrown(e).emit();
            }
        }

        @Override
        public void storeFailed(String message,
                SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_store_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class CopyStateImpl implements CopyState {
        private final String tag;
        private final MessageSet seqSet;
        private final String targetMailbox;
        private final boolean uid;

        CopyStateImpl(String tag, MessageSet seqSet, String targetMailbox,
                boolean uid) {
            this.tag = tag;
            this.seqSet = seqSet;
            this.targetMailbox = targetMailbox;
            this.uid = uid;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeCopy(tag, selectedMailbox, seqSet, targetMailbox, uid);
            } catch (IOException e) {
                events().warn("warn.failed_execute_copy").thrown(e).emit();
                sendTaggedNoQuietly(tag, "imap.err.internal_error");
            }
        }

        @Override
        public void copied(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.copy_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_copy_ok").thrown(e).emit();
            }
        }

        @Override
        public void copiedWithUid(long uidValidity, String sourceUids,
                String destUids, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag, "[COPYUID " + uidValidity + " "
                        + sourceUids + " " + destUids + "] "
                        + L10N.getString("imap.copy_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_copy_ok").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, "[TRYCREATE] " + message);
            } catch (IOException e) {
                events().warn("warn.failed_send_copy_no").thrown(e).emit();
            }
        }

        @Override
        public void copyFailed(String message,
                SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_copy_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class MoveStateImpl implements MoveState {
        private final String tag;
        private final MessageSet seqSet;
        private final String targetMailbox;
        private final boolean uid;

        MoveStateImpl(String tag, MessageSet seqSet, String targetMailbox,
                boolean uid) {
            this.tag = tag;
            this.seqSet = seqSet;
            this.targetMailbox = targetMailbox;
            this.uid = uid;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeMove(tag, selectedMailbox, seqSet, targetMailbox, uid);
            } catch (IOException e) {
                events().warn("warn.failed_execute_move").thrown(e).emit();
                sendTaggedNoQuietly(tag, "imap.err.internal_error");
            }
        }

        @Override
        public void messageExpunged(int sequenceNumber) {
            try {
                sendUntagged(sequenceNumber + " EXPUNGE");
            } catch (IOException e) {
                events().warn("warn.failed_send_move_expunge").thrown(e).emit();
            }
        }

        @Override
        public void moved(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.move_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_move_ok").thrown(e).emit();
            }
        }

        @Override
        public void movedWithUid(long uidValidity, String sourceUids,
                String destUids, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag, "[COPYUID " + uidValidity + " "
                        + sourceUids + " " + destUids + "] "
                        + L10N.getString("imap.move_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_move_ok").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, "[TRYCREATE] " + message);
            } catch (IOException e) {
                events().warn("warn.failed_send_move_no").thrown(e).emit();
            }
        }

        @Override
        public void moveFailed(String message,
                SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_move_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class CloseStateImpl implements CloseState {
        private final String tag;
        private final boolean expunge;

        CloseStateImpl(String tag, boolean expunge) {
            this.tag = tag;
            this.expunge = expunge;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            selectedHandler = null;
            executeClose(tag, expunge);
        }

        @Override
        public void closed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            selectedHandler = null;
            selectedMailbox = null;
            selectedMailboxName = null;
            selectedReadOnly = false;
            state = ImapState.AUTHENTICATED;
            try {
                String key = expunge ? "imap.close_complete"
                        : "imap.unselect_complete";
                sendTaggedOk(tag, L10N.getString(key));
            } catch (IOException e) {
                events().warn("warn.failed_send_close_unselect_ok").thrown(e).emit();
            }
        }

        @Override
        public void closeFailed(String message, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_close_unselect_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class ExpungeStateImpl implements ExpungeState {
        private final String tag;
        private final MessageSet uidSet;

        ExpungeStateImpl(String tag, MessageSet uidSet) {
            this.tag = tag;
            this.uidSet = uidSet;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            executeExpunge(tag, uidSet);
        }

        @Override
        public void messageExpunged(int sequenceNumber) {
            try {
                sendUntagged(sequenceNumber + " EXPUNGE");
            } catch (IOException e) {
                events().warn("warn.failed_send_expunge_notification").thrown(e).emit();
            }
        }

        @Override
        public void expungeComplete(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.expunge_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_expunge_ok").thrown(e).emit();
            }
        }

        @Override
        public void expungeFailed(String message, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_expunge_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class SearchStateImpl implements SearchState {
        private final String tag;
        private final boolean uid;
        private SearchCriteria criteria;

        SearchStateImpl(String tag, boolean uid) {
            this.tag = tag;
            this.uid = uid;
        }

        void setCriteria(SearchCriteria criteria) {
            this.criteria = criteria;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeSearchWithCriteria(tag, criteria, uid);
            } catch (IOException e) {
                events().warn("warn.failed_execute_search").thrown(e).emit();
                try {
                    sendTaggedNo(tag,
                            L10N.getString("imap.err.internal_error"));
                } catch (IOException e2) {
                    events().warn("warn.failed_send_search_error").thrown(e2).emit();
                }
            }
        }

        @Override
        public void deny(String message, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_search_denied").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class CreateStateImpl implements CreateState {
        private final String tag;
        private final String mailboxName;

        CreateStateImpl(String tag, String mailboxName) {
            this.tag = tag;
            this.mailboxName = mailboxName;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            executeCreate(tag, mailboxName);
        }

        @Override
        public void created(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.create_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_create_ok").thrown(e).emit();
            }
        }

        @Override
        public void created(String message, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedOk(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_create_ok").thrown(e).emit();
            }
        }

        @Override
        public void alreadyExists(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_create_no").thrown(e).emit();
            }
        }

        @Override
        public void cannotCreate(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_create_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class DeleteStateImpl implements DeleteState {
        private final String tag;
        private final String mailboxName;

        DeleteStateImpl(String tag, String mailboxName) {
            this.tag = tag;
            this.mailboxName = mailboxName;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            executeDelete(tag, mailboxName);
        }

        @Override
        public void deleted(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.delete_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_delete_ok").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_delete_no").thrown(e).emit();
            }
        }

        @Override
        public void cannotDelete(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_delete_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class RenameStateImpl implements RenameState {
        private final String tag;
        private final String oldName;
        private final String newName;

        RenameStateImpl(String tag, String oldName, String newName) {
            this.tag = tag;
            this.oldName = oldName;
            this.newName = newName;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            executeRename(tag, oldName, newName);
        }

        @Override
        public void renamed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.rename_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_rename_ok").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_rename_no").thrown(e).emit();
            }
        }

        @Override
        public void targetExists(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_rename_no").thrown(e).emit();
            }
        }

        @Override
        public void cannotRename(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_rename_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class SubscribeStateImpl implements SubscribeState {
        private final String tag;
        private final String mailboxName;
        private final boolean unsubscribe;

        SubscribeStateImpl(String tag, String mailboxName,
                boolean unsubscribe) {
            this.tag = tag;
            this.mailboxName = mailboxName;
            this.unsubscribe = unsubscribe;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            executeSubscribe(tag, mailboxName, unsubscribe);
        }

        @Override
        public void subscribed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedOk(tag,
                        L10N.getString("imap.subscribe_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_subscribe_ok").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_subscribe_no").thrown(e).emit();
            }
        }

        @Override
        public void subscribeFailed(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_subscribe_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class ListStateImpl implements ListState {
        private final String tag;
        private final boolean lsub;
        private final String reference;
        private final String pattern;

        ListStateImpl(String tag, boolean lsub, String reference,
                String pattern) {
            this.tag = tag;
            this.lsub = lsub;
            this.reference = reference;
            this.pattern = pattern;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            executeList(tag, reference, pattern, lsub);
        }

        @Override
        public ListWriter beginList() {
            return new ListWriterImpl();
        }

        @Override
        public void listEntry(Set<MailboxAttribute> attributes,
                String delimiter, String name) {
            try {
                StringBuilder attrStr = new StringBuilder();
                for (MailboxAttribute attr : attributes) {
                    if (attrStr.length() > 0) {
                        attrStr.append(' ');
                    }
                    attrStr.append(attr.getImapAtom());
                }
                String cmd = lsub ? "LSUB" : "LIST";
                String quotedName = quoteMailboxName(name);
                String response = cmd + " (" + attrStr + ") \""
                        + delimiter + "\" " + quotedName;
                sendUntagged(response);
            } catch (IOException e) {
                events().warn("warn.failed_send_list_lsub_entry").thrown(e).emit();
            }
        }

        @Override
        public void listComplete(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                String key = lsub ? "imap.lsub_complete"
                        : "imap.list_complete";
                sendTaggedOk(tag, L10N.getString(key));
            } catch (IOException e) {
                events().warn("warn.failed_send_list_lsub_ok").thrown(e).emit();
            }
        }

        @Override
        public void listFailed(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_list_lsub_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }

        private class ListWriterImpl implements ListWriter {

            @Override
            public void mailbox(Set<MailboxAttribute> attributes,
                    String delimiter, String name) {
                listEntry(attributes, delimiter, name);
            }

            @Override
            public void end(AuthenticatedHandler handler) {
                listComplete(handler);
            }
        }
    }

    private class AuthenticatedStatusStateImpl
            implements AuthenticatedStatusState {
        private final String tag;
        private final String mailboxName;
        private final String[] attrs;

        AuthenticatedStatusStateImpl(String tag, String mailboxName,
                String[] attrs) {
            this.tag = tag;
            this.mailboxName = mailboxName;
            this.attrs = attrs;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                executeStatus(tag, mailboxName, attrs);
            } catch (IOException e) {
                events().warn("warn.failed_execute_status").thrown(e).emit();
            }
        }

        @Override
        public void deny(String message, AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_status_no").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.status_failed"));
            } catch (IOException e) {
                events().warn("warn.failed_send_status_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class SelectedStatusStateImpl
            implements SelectedStatusState {
        private final String tag;
        private final String mailboxName;
        private final String[] attrs;

        SelectedStatusStateImpl(String tag, String mailboxName,
                String[] attrs) {
            this.tag = tag;
            this.mailboxName = mailboxName;
            this.attrs = attrs;
        }

        @Override
        public void proceed(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                executeStatus(tag, mailboxName, attrs);
            } catch (IOException e) {
                events().warn("warn.failed_execute_status").thrown(e).emit();
            }
        }

        @Override
        public void deny(String message, SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_status_no").thrown(e).emit();
            }
        }

        @Override
        public void mailboxNotFound(SelectedHandler handler) {
            selectedHandler = handler;
            try {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.status_failed"));
            } catch (IOException e) {
                events().warn("warn.failed_send_status_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class AppendStateImpl implements AppendState {
        private final String tag;
        private final long literalSize;
        private final boolean nonSync;
        private final String mailboxName;
        private final Set<Flag> flags;
        private final OffsetDateTime internalDate;

        AppendStateImpl(String tag, long literalSize, boolean nonSync,
                String mailboxName, Set<Flag> flags,
                OffsetDateTime internalDate) {
            this.tag = tag;
            this.literalSize = literalSize;
            this.nonSync = nonSync;
            this.mailboxName = mailboxName;
            this.flags = flags;
            this.internalDate = internalDate;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                executeAppendDirect(tag, mailboxName, flags, internalDate,
                        literalSize, nonSync);
            } catch (IOException e) {
                events().warn("warn.failed_execute_append").thrown(e).emit();
                sendTaggedNoQuietly(tag, "[TRYCREATE] ",
                        "imap.err.append_failed");
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public void readyForData(Mailbox mailbox,
                AppendDataHandler handler) {
            try {
                if (mailbox != null) {
                    // acceptLiteral() has no mailbox: the data handler
                    // owns the storage of the message. Where it has one,
                    // the handler is given the mailbox with an append
                    // begun and finishes it itself, with the mailbox's
                    // blocking methods: that is the contract of this
                    // handler (see AppendState#readyForData), and the
                    // server's own append, through proceed(), streams.
                    mailbox.startAppendMessage(flags, internalDate);
                }
                appendMailbox = mailbox;
                appendDataHandler = handler;
                appendTag = tag;
                appendLiteralRemaining = literalSize;
                appendMailboxName = mailboxName;
                appendMessageSize = literalSize;

                addSessionEvent("APPEND_START");
                addSessionAttribute("imap.append.mailbox", mailboxName);
                addSessionAttribute("imap.append.size", literalSize);

                if (!nonSync) {
                    sendContinuation(
                            L10N.getString("imap.ready_for_literal"));
                }
                // This may run well after dispatchCommand() has already
                // returned - an application's SelectedHandler/
                // AuthenticatedHandler.append() can defer calling this
                // (e.g. an async permission check) - so the lexer must be
                // told right here, not via a post-dispatch check like
                // SMTP's DATA/BDAT transition uses. See the matching call
                // in executeAppendDirect() for the synchronous path.
                lexer.enterLiteral(literalSize);
            } catch (IOException e) {
                events().warn("warn.failed_start_append")
                        .attr("mailbox_name", mailboxName)
                        .thrown(e).emit();
                try {
                    sendTaggedNo(tag, "[TRYCREATE] "
                            + L10N.getString("imap.err.append_failed"));
                } catch (IOException e2) {
                    events().warn("warn.failed_send_append_error").thrown(e2).emit();
                }
            }
        }

        @Override
        public void tryCreate(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, "[TRYCREATE] "
                        + L10N.getString("imap.err.append_failed"));
            } catch (IOException e) {
                events().warn("warn.failed_send_append_trycreate").thrown(e).emit();
            }
        }

        @Override
        public void appendFailed(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_append_no").thrown(e).emit();
            }
        }

        @Override
        public void acceptLiteral(int size, AppendDataHandler handler) {
            readyForData(appendMailbox, handler);
        }

        @Override
        public void mailboxNotFound(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, "[TRYCREATE] " + message);
            } catch (IOException e) {
                events().warn("warn.failed_send_append_no").thrown(e).emit();
            }
        }

        @Override
        public void cannotAppend(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_append_no").thrown(e).emit();
            }
        }

        @Override
        public void messageTooLarge(long maxSize,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, "[TOOBIG] "
                        + L10N.getString("imap.err.literal_too_large"));
            } catch (IOException e) {
                events().warn("warn.failed_send_append_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class AppendCompleteStateImpl implements AppendCompleteState {
        private final String tag;

        AppendCompleteStateImpl(String tag) {
            this.tag = tag;
        }

        @Override
        public void appended(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            addSessionEvent("APPEND_COMPLETE");
            try {
                sendTaggedOk(tag, L10N.getString("imap.append_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_append_ok").thrown(e).emit();
            }
        }

        @Override
        public void appendedWithUid(long uidValidity, long uid,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            addSessionEvent("APPEND_COMPLETE");
            addSessionAttribute("imap.append.uid", uid);
            try {
                sendTaggedOk(tag, "[APPENDUID " + uidValidity + " " + uid
                        + "] " + L10N.getString("imap.append_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_append_ok").thrown(e).emit();
            }
        }

        @Override
        public void appendFailed(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_append_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private class QuotaStateImpl implements QuotaState {
        enum Command { GET_QUOTA, GET_QUOTA_ROOT, SET_QUOTA }

        private final String tag;
        private final Command command;
        private final String quotaRootOrMailbox;
        private final String targetUser;
        private final long storageLimit;
        private final long messageLimit;

        QuotaStateImpl(String tag, Command command,
                String quotaRootOrMailbox, String targetUser) {
            this(tag, command, quotaRootOrMailbox, targetUser, -1, -1);
        }

        QuotaStateImpl(String tag, Command command,
                String quotaRootOrMailbox, String targetUser,
                long storageLimit, long messageLimit) {
            this.tag = tag;
            this.command = command;
            this.quotaRootOrMailbox = quotaRootOrMailbox;
            this.targetUser = targetUser;
            this.storageLimit = storageLimit;
            this.messageLimit = messageLimit;
        }

        @Override
        public void proceed(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                QuotaManager qm = server.getQuotaManager();
                switch (command) {
                    case GET_QUOTA: {
                        Quota quota = qm.getQuota(targetUser);
                        sendQuotaResponse(quotaRootOrMailbox, quota);
                        sendTaggedOk(tag,
                                L10N.getString("imap.quota_complete"));
                        break;
                    }
                    case GET_QUOTA_ROOT: {
                        String root = "";
                        String quotedMailbox =
                                quoteString(quotaRootOrMailbox);
                        String quotedRoot = quoteString(root);
                        sendUntagged("QUOTAROOT " + quotedMailbox
                                + " " + quotedRoot);
                        Quota quota = qm.getQuota(targetUser);
                        sendQuotaResponse(root, quota);
                        sendTaggedOk(tag,
                                L10N.getString("imap.quotaroot_complete"));
                        break;
                    }
                    case SET_QUOTA: {
                        qm.setUserQuota(targetUser, storageLimit,
                                messageLimit);
                        Quota quota = qm.getQuota(targetUser);
                        sendQuotaResponse(quotaRootOrMailbox, quota);
                        sendTaggedOk(tag,
                                L10N.getString("imap.setquota_complete"));
                        break;
                    }
                }
            } catch (IOException e) {
                events().warn("warn.failed_execute_quota_command").thrown(e).emit();
                try {
                    sendTaggedNo(tag,
                            L10N.getString("imap.err.quota_failed"));
                } catch (IOException e2) {
                    events().warn("warn.failed_send_quota_error").thrown(e2).emit();
                }
            }
        }

        @Override
        public void quotaNotSupported(AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag,
                        L10N.getString("imap.err.quota_not_supported"));
            } catch (IOException e) {
                events().warn("warn.failed_send_quota_not_supported").thrown(e).emit();
            }
        }

        @Override
        public void sendQuota(String quotaRoot,
                Map<String, long[]> resources,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                StringBuilder sb = new StringBuilder();
                String quotedRoot = quoteString(quotaRoot);
                sb.append("QUOTA ");
                sb.append(quotedRoot);
                sb.append(" (");
                boolean first = true;
                for (Map.Entry<String, long[]> entry
                        : resources.entrySet()) {
                    if (!first) {
                        sb.append(' ');
                    }
                    first = false;
                    String key = entry.getKey();
                    long[] vals = entry.getValue();
                    sb.append(key);
                    sb.append(' ');
                    sb.append(vals[0]);
                    sb.append(' ');
                    sb.append(vals[1]);
                }
                sb.append(')');
                String response = sb.toString();
                sendUntagged(response);
                sendTaggedOk(tag,
                        L10N.getString("imap.quota_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_quota_response").thrown(e).emit();
            }
        }

        @Override
        public void sendQuotaRoots(String mailboxName,
                List<String> quotaRoots,
                Map<String, Map<String, long[]>> quotas,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                StringBuilder rootsLine = new StringBuilder();
                String quotedMailbox = quoteString(mailboxName);
                rootsLine.append("QUOTAROOT ");
                rootsLine.append(quotedMailbox);
                for (String root : quotaRoots) {
                    String quotedRoot = quoteString(root);
                    rootsLine.append(' ');
                    rootsLine.append(quotedRoot);
                }
                String rootsResponse = rootsLine.toString();
                sendUntagged(rootsResponse);

                for (Map.Entry<String, Map<String, long[]>> entry
                        : quotas.entrySet()) {
                    StringBuilder sb = new StringBuilder();
                    String quotedKey = quoteString(entry.getKey());
                    sb.append("QUOTA ");
                    sb.append(quotedKey);
                    sb.append(" (");
                    boolean first = true;
                    Map<String, long[]> resMap = entry.getValue();
                    for (Map.Entry<String, long[]> res
                            : resMap.entrySet()) {
                        if (!first) {
                            sb.append(' ');
                        }
                        first = false;
                        String resKey = res.getKey();
                        long[] vals = res.getValue();
                        sb.append(resKey);
                        sb.append(' ');
                        sb.append(vals[0]);
                        sb.append(' ');
                        sb.append(vals[1]);
                    }
                    sb.append(')');
                    String quotaResponse = sb.toString();
                    sendUntagged(quotaResponse);
                }
                sendTaggedOk(tag,
                        L10N.getString("imap.quotaroot_complete"));
            } catch (IOException e) {
                events().warn("warn.failed_send_quotaroot_response").thrown(e).emit();
            }
        }

        @Override
        public void quotaFailed(String message,
                AuthenticatedHandler handler) {
            authenticatedHandler = handler;
            try {
                sendTaggedNo(tag, message);
            } catch (IOException e) {
                events().warn("warn.failed_send_quota_no").thrown(e).emit();
            }
        }

        @Override
        public void serverShuttingDown() {
            doServerShuttingDown();
        }
    }

    private void doServerShuttingDown() {
        try {
            sendUntagged("BYE "
                    + L10N.getString("imap.server_shutting_down"));
        } catch (IOException e) {
            events().warn("warn.failed_send_shutdown_bye").thrown(e).emit();
        }
        closeEndpoint();
    }
}
