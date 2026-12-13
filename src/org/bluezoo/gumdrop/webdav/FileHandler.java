/*
 * FileHandler.java
 * Copyright (C) 2005, 2013, 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.webdav;

import org.bluezoo.gumdrop.http.HeaderFields;
import org.bluezoo.gonzalez.XMLWriter;
import org.bluezoo.util.ByteArrays;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.StorageExecutor;
import org.bluezoo.gumdrop.http.server.DefaultHttpRequestHandler;
import org.bluezoo.gumdrop.util.AsyncFile;
import org.bluezoo.gumdrop.util.ByteBufferPool;
import org.bluezoo.gumdrop.http.HttpConditionalRequests;
import org.bluezoo.gumdrop.http.HttpDateFormat;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.mime.ContentDisposition;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.quota.QuotaPolicy;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.text.MessageFormat;
import java.text.ParseException;
import java.util.Queue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * HTTP request handler for serving files from the filesystem.
 *
 * <p>This handler supports GET, HEAD, OPTIONS, PUT, and DELETE methods
 * (RFC 9110) for serving and managing files within a configured
 * document root.
 *
 * <p>When WebDAV is enabled, this handler additionally supports
 * RFC 4918 distributed authoring methods: PROPFIND, PROPPATCH, MKCOL,
 * COPY, MOVE, LOCK, and UNLOCK.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4918">RFC 4918 - WebDAV</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9110">RFC 9110 - HTTP Semantics</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
class FileHandler extends DefaultHttpRequestHandler {

    @Override
    public boolean decodeRequestContentCoding() {
        return true;
    }

    @Override
    public boolean encodeResponseContentCoding() {
        return true;
    }

    private static final Logger LOGGER = Logger.getLogger(FileHandler.class.getName());

    private EventLogger events() {
        SelectorLoop loop = response != null ? response.getSelectorLoop() : null;
        TelemetryConfig telemetry = loop != null ? loop.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(FileHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.webdav.L10N");

    private static final HttpDateFormat dateFormat = new HttpDateFormat();

    private final Path rootPath;
    /** Cached {@link Path#toRealPath()} of {@link #rootPath}; computed at construction. */
    private final Path canonicalRoot;
    private final boolean allowWrite;
    private final boolean webdavEnabled;
    private final String allowedOptions;
    private final String[] welcomeFiles;
    private final Map<String, String> contentTypes;
    private final WebDAVLockManager lockManager;

    /** The locks covering the resources of the PROPFIND batch being written, read off the loop with the batch. */
    private Map<Path, List<WebDAVLock>> propfindLocks;
    private final DeadPropertyStore deadPropertyStore;

    /**
     * The unbound {@link Realm} RFC 3744 privileges are checked
     * against, or null if ACL support isn't configured.
     * See {@link #aclEnabled}.
     */
    private final Realm serverRealm;
    /** True when both WebDAV and RFC 3744 ACL support are active for this handler. */
    private final boolean aclEnabled;
    /** {@link #serverRealm} bound to this stream's {@link SelectorLoop} (see {@code Realm#forSelectorLoop}), lazily set in {@link #endHeaders}. */
    private Realm realm;
    /**
     * The authenticated principal for this request, or null if
     * unauthenticated -- read once in {@link #endHeaders} from
     * {@link HttpResponse#getPrincipal()}, which is populated by
     * whatever HTTP authentication (Basic, Digest, Bearer, mTLS) is
     * configured on the listener this handler is deployed behind, not
     * by this class.
     */
    private Principal principal;
    /** Roles the principal holds among the {@code webdav:} privilege roles, resolved before the request is processed. */
    private final Set<String> grantedRoles = new HashSet<String>();
    /** Body events received while privilege roles are being resolved; null once resolved. */
    private List<Runnable> heldEvents;

    // Request state
    private String method;
    private String requestPath;
    private Path path;
    /** Set during offloaded PROPPATCH/LOCK prep when known; used for hrefs. */
    private boolean pathIsDirectory;
    private long requestContentLength = -1;
    private int depth = DavConstants.DEPTH_INFINITY;
    private String destination;
    private boolean overwrite = true;
    private String lockToken;
    private String ifHeader;
    
    // PUT/WebDAV request body state
    private AsyncFile asyncWriteChannel;
    // writes of the body submitted and not yet complete
    private int pendingWrites = 0;
    private long bytesReceived = 0;
    private boolean fileExistedBeforePut = false;
    private boolean requestBodyExpected = false;
    private boolean putFinalized = false;
    private boolean allRequestBodyReceived = false;
    
    // GET response body state
    private AsyncFile asyncReadChannel;
    private long readPosition = 0;
    
    // WebDAV request body accumulation
    private ByteBuffer requestBodyBuffer;
    private WebDAVRequestParser webdavParser;
    private List<Header> requestHeaders;

    /** The response of the stream carrying the request. */
    private final HttpResponse response;

    /** Set once body bytes have arrived (the request has a body). */
    private boolean bodyReceived;

    /**
     * Maximum size, in bytes, of a WebDAV request body (PROPFIND/PROPPATCH/
     * LOCK). These are small control documents; a cap bounds the work done by
     * the XML parser and mitigates entity-expansion ("billion laughs") and
     * oversized-body denial-of-service attempts.
     */
    private static final long MAX_WEBDAV_REQUEST_BODY = 1L << 20; // 1 MiB
    private long webdavBytesReceived = 0;
    private boolean webdavBodyTooLarge = false;

    /**
     * What to do if this request turns out to have no body at all --
     * e.g. RFC 4918 section 9.1's "empty PROPFIND body means allprop", or
     * section 9.10's "LOCK with no body means a default exclusive write lock".
     * Set by a handler method that has eagerly started expecting a body
     * (see the {@link #webdavParser} field), so it doesn't have to
     * decide up front whether one is actually coming -- it can't: the
     * request-handler event sequence only calls {@link #bodyContent} at all
     * if the request has a body, and {@link #endHeaders} (where these methods
     * run) fires before that's known. In particular, {@code
     * Content-Length} is not a reliable signal here -- it's absent for
     * chunked transfer-coding (RFC 9112 section 7.1) and never sent at all
     * under HTTP/2/3 unless the client chooses to (RFC 9113/9114 place
     * no such requirement on it). Cleared by {@link #bodyContent}
     * as soon as a real body is confirmed to be arriving; run from
     * {@link #endMessage} if still set once the stream closes --
     * the only point "no body ever arrived" can be known for certain.
     */
    private Runnable pendingNoBodyAction;

    FileHandler(HttpResponse response, Path rootPath, boolean allowWrite, boolean webdavEnabled,
                String allowedOptions, String[] welcomeFiles,
                Map<String, String> contentTypes, WebDAVLockManager lockManager,
                DeadPropertyStore deadPropertyStore, Realm realm) {
        this.response = response;
        this.rootPath = rootPath;
        Path canonical;
        try {
            canonical = rootPath.toRealPath();
        } catch (IOException e) {
            canonical = rootPath.toAbsolutePath().normalize();
        }
        this.canonicalRoot = canonical;
        this.allowWrite = allowWrite;
        this.webdavEnabled = webdavEnabled;
        this.allowedOptions = allowedOptions;
        this.welcomeFiles = welcomeFiles;
        this.contentTypes = contentTypes;
        this.lockManager = lockManager;
        this.deadPropertyStore = deadPropertyStore;
        this.serverRealm = realm;
        this.aclEnabled = webdavEnabled && realm != null;
    }

    // The request, assembled from the message events; processing starts when
    // its header section ends.
    private final List<Header> headers = new ArrayList<Header>();

    private static String text(ByteBuffer b) {
        byte[] octets = new byte[b.remaining()];
        b.duplicate().get(octets);
        return new String(octets, StandardCharsets.ISO_8859_1);
    }

    @Override
    public void method(HttpMethod method) {
        headers.add(new Header(":method", method.name()));
    }

    @Override
    public void target(ByteBuffer target) {
        headers.add(new Header(":path", text(target)));
    }

    @Override
    public void scheme(ByteBuffer scheme) {
        headers.add(new Header(":scheme", text(scheme)));
    }

    @Override
    public void authority(ByteBuffer authority) {
        headers.add(new Header(":authority", text(authority)));
    }

    @Override
    public void contentType(ContentType contentType) {
        headers.add(new Header("content-type", contentType.toHeaderValue()));
    }

    @Override
    public void contentDisposition(ContentDisposition contentDisposition) {
        headers.add(new Header("content-disposition", contentDisposition.toHeaderValue()));
    }

    @Override
    public void longHeader(String name, long value) {
        headers.add(new Header(name, Long.toString(value)));
    }

    @Override
    public void dateHeader(String name, java.time.Instant value) {
        headers.add(new Header(name, new org.bluezoo.gumdrop.http.HttpDateFormat().format(value.toEpochMilli())));
    }

    @Override
    public void header(String name, ByteBuffer value) {
        headers.add(new Header(name, text(value)));
    }

    @Override
    public void endHeaders() {
        SelectorLoop loop = response.getSelectorLoop();
        if (deadPropertyStore != null) {
            deadPropertyStore.setGumdrop((loop != null) ? loop.getGumdrop() : null);
        }
        if (aclEnabled) {
            // RFC 3744: privileges are checked against whoever the
            // listener's own HTTP authentication (Basic/Digest/Bearer/
            // mTLS -- configured independently of WebDAV, see
            // WebDAVRequestHandler.Builder#realm) already authenticated
            // this request as; this class performs no authentication of
            // its own.
            principal = response.getPrincipal();
            realm = (loop != null) ? serverRealm.forSelectorLoop(loop) : serverRealm;
            if (principal != null) {
                // Realm lookups are asynchronous (an LDAP realm talks to
                // a directory), so resolve every privilege role up front;
                // body events arriving meanwhile are held and replayed.
                heldEvents = new ArrayList<Runnable>();
                resolvePrivilegeRoles(principal.getName(), new Runnable() {
                    @Override
                    public void run() {
                        List<Runnable> held = heldEvents;
                        heldEvents = null;
                        startRequest();
                        replay(held);
                    }
                });
                return;
            }
        }
        startRequest();
    }

    private void startRequest() {
        // Extract request info from headers
        this.requestHeaders = headers;
        method = HeaderFields.getValue(headers, ":method");
        requestPath = HeaderFields.getValue(headers, ":path");
        
        if ("*".equals(requestPath)) {
            path = null;
        } else if (requestPath != null) {
            // Lexical resolve only - no Files.* on the SelectorLoop.
            // Disk containment / toRealPath run inside each method's offload.
            path = resolvePathLexical(requestPath);
        }
        
        String contentLengthHeader = HeaderFields.getValue(headers, "content-length");
        if (contentLengthHeader != null) {
            try {
                requestContentLength = Long.parseLong(contentLengthHeader);
            } catch (NumberFormatException e) {
                // ignore
            }
        }
        
        // Parse WebDAV headers
        if (webdavEnabled) {
            String depthHeader = HeaderFields.getValue(headers, DavConstants.HEADER_DEPTH);
            if (depthHeader != null) {
                if ("0".equals(depthHeader)) {
                    depth = DavConstants.DEPTH_0;
                } else if ("1".equals(depthHeader)) {
                    depth = DavConstants.DEPTH_1;
                } else {
                    depth = DavConstants.DEPTH_INFINITY;
                }
            }
            destination = HeaderFields.getValue(headers, DavConstants.HEADER_DESTINATION);
            String overwriteHeader = HeaderFields.getValue(headers, DavConstants.HEADER_OVERWRITE);
            overwrite = overwriteHeader == null || !"F".equalsIgnoreCase(overwriteHeader);
            lockToken = HeaderFields.getValue(headers, DavConstants.HEADER_LOCK_TOKEN);
            ifHeader = HeaderFields.getValue(headers, DavConstants.HEADER_IF);
        }
        
        // Process the request
        try {
            processRequest(response);
        } catch (Exception e) {
            events().error("severe.error_processing_file_request").thrown(e).emit();
            sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    public void bodyContent(ByteBuffer data) {
        if (heldEvents != null) {
            final ByteBuffer copy = ByteBuffer.allocate(data.remaining());
            copy.put(data);
            copy.flip();
            heldEvents.add(new Runnable() {
                @Override
                public void run() {
                    bodyContent(copy);
                }
            });
            return;
        }
        // A real body is confirmed to be arriving -- see the
        // pendingNoBodyAction field comment.
        bodyReceived = true;
        pendingNoBodyAction = null;
        // Handle WebDAV request body (PROPFIND, PROPPATCH, LOCK)
        if (webdavParser != null) {
            webdavBytesReceived += data.remaining();
            if (webdavBytesReceived > MAX_WEBDAV_REQUEST_BODY) {
                // Stop feeding the parser; the request is rejected with 413 in
                // the end of the message. This bounds parser work regardless of the
                // declared Content-Length or transfer encoding.
                if (!webdavBodyTooLarge) {
                    webdavBodyTooLarge = true;
                    events().warn("warn.request_body_too_large")
                            .attr("max_bytes", MAX_WEBDAV_REQUEST_BODY).emit();
                }
                return;
            }
            try {
                webdavParser.receive(data.duplicate());
            } catch (IOException e) {
                events().warn("warn.error_parsing_webdav_request_body").thrown(e).emit();
            }
            return;
        }
        
        if (!requestBodyExpected || asyncWriteChannel == null) {
            return;
        }
        
        // Copy data - the buffer is only valid during the callback
        int len = data.remaining();
        ByteBuffer copy = ByteBufferPool.acquire(len);
        copy.put(data).flip();
        // Pieces already read arrive before the first write completes, so
        // each has its place in the file from the start
        final long offset = bytesReceived;
        bytesReceived += len;
        pendingWrites++;
        
        if (requestContentLength > 0 && bytesReceived >= requestContentLength) {
            allRequestBodyReceived = true;
        }
        
        response.pauseRequestBody();
        asyncWriteChannel.write(copy, offset, copy, new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer result, ByteBuffer attachment) {
                final CompletionHandler<Integer, ByteBuffer> handler = this;
                response.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (attachment.hasRemaining()) {
                            // Partial write - retry with remaining data.
                            // The position is how much has been written.
                            if (asyncWriteChannel != null) {
                                asyncWriteChannel.write(attachment,
                                        offset + attachment.position(), attachment, handler);
                            }
                            return;
                        }
                        ByteBufferPool.release(attachment);
                        if (--pendingWrites > 0) {
                            return;
                        }
                        response.resumeRequestBody();
                        if (allRequestBodyReceived) {
                            finalizePutRequest(response);
                        }
                    }
                });
            }

            @Override
            public void failed(Throwable exc, ByteBuffer attachment) {
                events().error("severe.error_writing_request_body_to_file").thrown(exc).emit();
                closeWriteChannel();
                ByteBufferPool.release(attachment);
                response.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                    }
                });
            }
        });
    }

    /** The request body has all arrived: finish what it was for. */
    private void endRequestBody() {
        // Finalize WebDAV request
        if (webdavParser != null) {
            if (webdavBodyTooLarge) {
                sendError(response, HttpStatus.PAYLOAD_TOO_LARGE);
                return;
            }
            try {
                webdavParser.close();
                finalizeWebDAVRequest(response);
            } catch (IOException e) {
                events().warn("warn.error_finalizing_webdav_request").thrown(e).emit();
                sendError(response, HttpStatus.BAD_REQUEST);
            }
            return;
        }
        
        // Finalize PUT request when body ends
        if (requestBodyExpected && asyncWriteChannel != null) {
            allRequestBodyReceived = true;
            if (pendingWrites == 0) {
                finalizePutRequest(response);
            }
        }
    }

    @Override
    public void endMessage() {
        if (heldEvents != null) {
            heldEvents.add(new Runnable() {
                @Override
                public void run() {
                    endMessage();
                }
            });
            return;
        }
        if (bodyReceived) {
            endRequestBody();
        }
        // No bodyContent ever fired for this request -- it
        // genuinely has no body (see the pendingNoBodyAction field
        // comment for why this, not Content-Length, is what's checked).
        if (pendingNoBodyAction != null) {
            Runnable action = pendingNoBodyAction;
            pendingNoBodyAction = null;
            action.run();
        }
        // Clean up resources; a file still being written is closed once
        // it has been
        if (pendingWrites == 0) {
            closeWriteChannel();
        }
        // not the read channel: the response it feeds may still be going out,
        // and it is closed at the end of the file or when the message fails
        webdavParser = null;
    }

    private void processRequest(HttpResponse response) throws IOException {
        if ("GET".equals(method) || "HEAD".equals(method)) {
            handleGetOrHead(response);
        } else if ("OPTIONS".equals(method)) {
            handleOptions(response);
        } else if ("DELETE".equals(method)) {
            handleDelete(response);
        } else if ("PUT".equals(method)) {
            handlePut(response);
        } else if (webdavEnabled && "PROPFIND".equals(method)) {
            handlePropfind(response);
        } else if (webdavEnabled && "PROPPATCH".equals(method)) {
            handleProppatch(response);
        } else if (webdavEnabled && "MKCOL".equals(method)) {
            handleMkcol(response);
        } else if (webdavEnabled && "COPY".equals(method)) {
            handleCopy(response);
        } else if (webdavEnabled && "MOVE".equals(method)) {
            handleMove(response);
        } else if (webdavEnabled && "LOCK".equals(method)) {
            handleLock(response);
        } else if (webdavEnabled && "UNLOCK".equals(method)) {
            handleUnlock(response);
        } else if (aclEnabled && "ACL".equals(method)) {
            handleAcl(response);
        } else {
            sendError(response, HttpStatus.METHOD_NOT_ALLOWED);
        }
    }

    /**
     * Returns the shared {@link StorageExecutor}, or null when no server is
     * running (a unit-test harness, say).
     */
    private static StorageExecutor storageExecutor(HttpResponse response) {
        SelectorLoop loop = response.getSelectorLoop();
        Gumdrop gumdrop = (loop != null) ? loop.getGumdrop() : null;
        return (gumdrop != null) ? gumdrop.getStorageExecutor() : null;
    }

    /**
     * Runs a blocking filesystem operation on the shared {@link StorageExecutor}
     * and delivers the outcome back on this request's SelectorLoop thread (via
     * {@link HttpResponse#execute}), so the callback continuation may
     * safely touch the {@link HttpResponse}.
     *
     * <p>Handlers must call this instead of blocking the loop with
     * {@code java.nio.file.Files} metadata/tree operations, which would stall
     * every other connection multiplexed on the same loop.
     *
     * <p>If no executor is available (e.g. a unit-test harness with no running
     * server), the operation runs inline; callers therefore observe identical
     * behaviour whether or not the pool is present.
     *
     * @param <T> the result type of the blocking operation
     * @param response the response state used to marshal the callback to the loop
     * @param op the blocking work to run off the loop
     * @param callback invoked on the loop with the operation's result or error
     */
    private <T> void offload(final HttpResponse response,
            final Callable<T> op, final StorageExecutor.Callback<T> callback) {
        StorageExecutor exec = storageExecutor(response);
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
        exec.submit(new Executor() {
            @Override
            public void execute(Runnable command) {
                response.execute(command);
            }
        }, op, callback);
    }

    /**
     * Plan for a GET/HEAD response, computed off the loop by
     * {@link #computeGetPlan()} so the emitting stage never blocks.
     */
    private static final class GetPlan {
        HttpStatus error;       // if set: send this error status
        boolean notModified;    // 304 Not Modified
        long lastModified;      // for 200/304 Last-Modified header
        String entityTag;         // for 200/304 ETag header
        Path listing;           // the directory to list, if it is one
        Path file;              // file to serve (200 with body)
        long size;              // file size
        String contentType;     // file content type
        AsyncFile channel; // opened off-loop for GET body
    }

    /** RFC 9110 section 13 (conditional GET/HEAD), RFC 9111 validators. */
    private void handleGetOrHead(HttpResponse response) {
        final StorageExecutor storage = storageExecutor(response);
        offload(response, new Callable<GetPlan>() {
            @Override
            public GetPlan call() throws IOException {
                return computeGetPlan(storage);
            }
        }, new StorageExecutor.Callback<GetPlan>() {
            @Override
            public void completed(GetPlan plan) {
                emitGetPlan(response, plan);
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_get_head").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /** Whether {@code candidate} is a dead property sidecar, and so is not a resource. */
    private boolean isSidecarPath(Path candidate) {
        return deadPropertyStore != null
                ? deadPropertyStore.isSidecar(candidate)
                : DeadPropertyStore.isSidecarFile(candidate);
    }

    /** As {@link #isSidecarPath} for a file name. */
    private boolean isSidecarName(String name) {
        return deadPropertyStore != null
                ? deadPropertyStore.isSidecarEntry(name)
                : DeadPropertyStore.isSidecarName(name);
    }

    /** Gathers all metadata for a GET/HEAD off the loop (blocking). */
    private GetPlan computeGetPlan(StorageExecutor storage) throws IOException {
        GetPlan plan = new GetPlan();
        if (path == null || !bindCanonicalPath() || !Files.exists(path)
                || isSidecarPath(path)) {
            plan.error = HttpStatus.NOT_FOUND;
            return plan;
        }

        Path target = path;
        if (Files.isDirectory(target)) {
            Path indexFile = findIndexFile(target);
            if (indexFile != null) {
                target = indexFile;
            } else {
                plan.listing = target;
                return plan;
            }
        }

        if (!Files.isReadable(target)) {
            plan.error = HttpStatus.FORBIDDEN;
            return plan;
        }

        plan.file = target;
        BasicFileAttributes attrs =
                Files.readAttributes(target, BasicFileAttributes.class);
        plan.size = attrs.size();
        plan.lastModified = attrs.lastModifiedTime().toMillis();
        plan.contentType = getContentType(target);
        plan.entityTag = "\"" + generateETag(target, attrs) + "\"";
        String ifNoneMatch = requestHeaders != null
                ? HeaderFields.getValue(requestHeaders, "if-none-match") : null;
        String ifModifiedSince = requestHeaders != null
                ? HeaderFields.getValue(requestHeaders, "if-modified-since") : null;
        if (HttpConditionalRequests.shouldReturnNotModified(
                ifNoneMatch, ifModifiedSince, plan.lastModified,
                plan.entityTag)) {
            plan.notModified = true;
            return plan;
        }
        // Opening is blocking - must stay inside this offloaded plan.
        if ("GET".equals(method) && plan.size > 0) {
            plan.channel = AsyncFile.open(storage, target,
                    StandardOpenOption.READ);
        }
        return plan;
    }

    /** Emits a {@link GetPlan} on the loop thread. */
    private void emitGetPlan(HttpResponse response, GetPlan plan) {
        if (plan.error != null) {
            sendError(response, plan.error);
            return;
        }

        if (plan.listing != null) {
            response.status(HttpStatus.OK.code);
            response.header("Content-Type", "text/html; charset=utf-8");
            if ("GET".equals(method)) {
                // generated as it is sent, so its length is not known
                new ListingStream(response, plan.listing, requestPath).next();
            } else {
                response.endMessage();
            }
            return;
        }

        if (plan.notModified) {
            response.status(HttpStatus.NOT_MODIFIED.code);
            response.header("Last-Modified", dateFormat.format(plan.lastModified));
            if (plan.entityTag != null) {
                response.header("ETag", plan.entityTag);
            }
            end(response);
            return;
        }

        response.status(HttpStatus.OK.code);
        response.header("Last-Modified", dateFormat.format(plan.lastModified));
        if (plan.entityTag != null) {
            response.header("ETag", plan.entityTag);
        }
        response.header("Content-Type", plan.contentType);
        response.longHeader("Content-Length", plan.size);

        if ("GET".equals(method)) {
            if (plan.size > 0 && plan.channel != null) {
                asyncReadChannel = plan.channel;
                readPosition = 0;
                response.endHeaders();
                readNextChunk(response);
                // endMessage() invoked from readNextChunk
            } else {
                if (plan.channel != null) {
                    try {
                        plan.channel.close();
                    } catch (IOException e) {
                        // ignore
                    }
                }
                end(response);
            }
        } else {
            if (plan.channel != null) {
                try {
                    plan.channel.close();
                } catch (IOException e) {
                    // ignore
                }
            }
            end(response);
        }
    }

    private void readNextChunk(HttpResponse response) {
        ByteBuffer buf = ByteBufferPool.acquire(8192);
        long pos = readPosition;
        asyncReadChannel.read(buf, pos, buf, new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer result, ByteBuffer attachment) {
                int bytesRead = result;
                if (bytesRead <= 0) {
                    // EOF (bytesRead < 0) or empty read at end (bytesRead == 0)
                    closeReadChannel();
                    ByteBufferPool.release(attachment);
                    response.execute(new Runnable() {
                        @Override
                        public void run() {
                            end(response);
                        }
                    });
                    return;
                }
                readPosition += bytesRead;
                response.execute(new Runnable() {
                    @Override
                    public void run() {
                        attachment.flip();
                        writeThen(response, attachment, new Runnable() {
                            @Override
                            public void run() {
                                ByteBufferPool.release(attachment);
                                response.onWritable(new Runnable() {
                                    @Override
                                    public void run() {
                                        readNextChunk(response);
                                    }
                                });
                            }
                        });
                    }
                });
            }

            @Override
            public void failed(Throwable exc, ByteBuffer attachment) {
                events().error("severe.error_reading_file").thrown(exc).emit();
                closeReadChannel();
                ByteBufferPool.release(attachment);
                response.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                    }
                });
            }
        });
    }

    private void closeReadChannel() {
        if (asyncReadChannel != null) {
            try {
                asyncReadChannel.close();
            } catch (IOException e) {
                events().warn("warn.error_closing_read_channel").thrown(e).emit();
            }
            asyncReadChannel = null;
        }
    }

    /** RFC 9110 section 9.3.7 (OPTIONS); RFC 4918 section 18 (DAV header, compliance classes 1,2). */
    private void handleOptions(HttpResponse response) {
        response.status(HttpStatus.OK.code);
        response.header("Allow", allowedOptions);
        if (webdavEnabled) {
            // RFC 3744 section 2: servers supporting the ACL extension MUST
            // include "access-control" as a field in this header.
            response.header(DavConstants.HEADER_DAV, aclEnabled ? "1,2,access-control" : "1,2");
        }
        end(response);
    }

    /**
     * RFC 3744 section 8.1 (ACL method). This server derives RFC 3744
     * privileges from {@link Realm#isUserInRole} rather than storing a
     * separate, independently-modifiable ACL for each resource, so an
     * actual ACE grant/deny mutation has nowhere meaningful to be
     * written to. RFC 3744 explicitly anticipates this: a server MAY
     * refuse any ACL modification it can't support (section 8.1, "a server
     * MAY reject the ACL request"), so this always responds 403
     * Forbidden. {@code DAV:acl}/{@code DAV:current-user-privilege-set}
     * remain fully readable via PROPFIND.
     */
    private void handleAcl(HttpResponse response) {
        sendError(response, HttpStatus.FORBIDDEN);
    }

    /**
     * RFC 9110 section 9.3.5 (DELETE); RFC 4918 section 9.6.1 (collection DELETE).
     *
     * <p>For files, deletes the resource and returns 204 No Content.
     * For collections (directories), recursively deletes all member resources
     * depth-first. If any individual deletion fails, a 207 Multi-Status
     * response is returned listing the failed resources.
     */
    private void handleDelete(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.METHOD_NOT_ALLOWED);
            return;
        }

        offload(response, new Callable<DeletePlan>() {
            @Override
            public DeletePlan call() throws IOException {
                return computeDeletePlan();
            }
        }, new StorageExecutor.Callback<DeletePlan>() {
            @Override
            public void completed(DeletePlan plan) {
                emitDeletePlan(response, plan);
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_delete").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /**
     * Outcome of a DELETE, computed off the loop: either a single status or,
     * for a partially failed collection DELETE, a 207 Multi-Status error list.
     */
    private static final class DeletePlan {
        HttpStatus status;
        List<String[]> multiStatus;
    }

    /** Performs the blocking DELETE work off the loop. */
    private DeletePlan computeDeletePlan() throws IOException {
        DeletePlan plan = new DeletePlan();
        if (path == null || !bindCanonicalPath()) {
            plan.status = HttpStatus.BAD_REQUEST;
            return plan;
        }
        if (!Files.exists(path)) {
            plan.status = HttpStatus.NOT_FOUND;
            return plan;
        }
        if (!checkLockToken(path)) {
            plan.status = HttpStatus.LOCKED;
            return plan;
        }

        if (Files.isDirectory(path)) {
            List<String[]> errors = collectionDelete();
            if (errors.isEmpty()) {
                if (deadPropertyStore != null) {
                    deadPropertyStore.deleteTree(path);
                }
                plan.status = HttpStatus.NO_CONTENT;
                events().info("info.deleted_collection").attr("path", String.valueOf(path)).emit();
            } else {
                plan.multiStatus = errors;
            }
            return plan;
        }

        try {
            Files.delete(path);
            if (deadPropertyStore != null) {
                deadPropertyStore.deleteProperties(path);
            }
            plan.status = HttpStatus.NO_CONTENT;
            events().info("info.deleted_file").attr("path", String.valueOf(path)).emit();
        } catch (IOException e) {
            events().warn("warn.failed_delete_file").attr("path", String.valueOf(path)).thrown(e).emit();
            plan.status = HttpStatus.FORBIDDEN;
        }
        return plan;
    }

    /** Emits a {@link DeletePlan} on the loop thread. */
    private void emitDeletePlan(HttpResponse response, DeletePlan plan) {
        if (plan.multiStatus != null) {
            try {
                sendDeleteMultiStatus(response, plan.multiStatus);
            } catch (IOException e) {
                events().error("severe.delete_multi_status_error").thrown(e).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
            return;
        }
        if (plan.status == HttpStatus.NO_CONTENT) {
            response.status(HttpStatus.NO_CONTENT.code);
            end(response);
        } else {
            sendError(response, plan.status);
        }
    }

    /**
     * RFC 4918 section 9.6.1 - recursively deletes a collection depth-first (files
     * first, then empty directories, then the collection root), returning the
     * list of per-resource failures (empty if fully successful). Runs off the
     * loop as it walks the whole tree.
     */
    private List<String[]> collectionDelete() throws IOException {
        final List<String[]> errors = new ArrayList<>();

        // Walk the tree depth-first: delete files first, then directories
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    errors.add(new String[]{getHref(file, false), "HTTP/1.1 403 Forbidden"});
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                errors.add(new String[]{getHref(file, false), "HTTP/1.1 403 Forbidden"});
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                if (!dir.equals(path)) {
                    try {
                        Files.delete(dir);
                    } catch (IOException e) {
                        errors.add(new String[]{getHref(dir, true), "HTTP/1.1 403 Forbidden"});
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });

        // Delete the collection itself
        if (errors.isEmpty()) {
            try {
                Files.delete(path);
            } catch (IOException e) {
                errors.add(new String[]{getHref(path, true), "HTTP/1.1 403 Forbidden"});
            }
        }

        return errors;
    }

    /**
     * Sends a 207 Multi-Status response for a partially failed collection DELETE.
     * RFC 4918 section 9.6.1 - only resources that failed are listed.
     */
    private void sendDeleteMultiStatus(HttpResponse response, List<String[]> errors)
            throws IOException {
        XMLWriter xml = startXmlResponse(response, HttpStatus.MULTI_STATUS);

        davStart(xml, DavConstants.ELEM_MULTISTATUS);
        xml.writeNamespace(DavConstants.PREFIX, DavConstants.NAMESPACE);

        for (String[] error : errors) {
            davStart(xml, DavConstants.ELEM_RESPONSE);

            davStart(xml, DavConstants.ELEM_HREF);
            davText(xml, error[0]);
            davEnd(xml, DavConstants.ELEM_HREF);

            davStart(xml, DavConstants.ELEM_STATUS);
            davText(xml, error[1]);
            davEnd(xml, DavConstants.ELEM_STATUS);

            davEnd(xml, DavConstants.ELEM_RESPONSE);
        }

        davEnd(xml, DavConstants.ELEM_MULTISTATUS);
        xml.close();

        end(response);
    }

    /**
     * Outcome of PUT open/setup, computed off the loop so exists /
     * createDirectories / {@code AFC.open} never run on the SelectorLoop.
     */
    private static final class PutPlan {
        HttpStatus error;
        boolean existed;
        AsyncFile channel;
    }

    /** RFC 9110 section 9.3.4 (PUT) - 201 Created / 204 No Content. */
    private void handlePut(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.METHOD_NOT_ALLOWED);
            return;
        }

        if (path == null) {
            sendError(response, HttpStatus.BAD_REQUEST);
            return;
        }

        // Pause body until the write channel is open (AFC.open is offloaded).
        response.pauseRequestBody();
        // what has already been read still arrives: keep it for the channel
        heldEvents = new ArrayList<Runnable>();
        final StorageExecutor storage = storageExecutor(response);
        offload(response, new Callable<PutPlan>() {
            @Override
            public PutPlan call() throws IOException {
                return computePutPlan(storage);
            }
        }, new StorageExecutor.Callback<PutPlan>() {
            @Override
            public void completed(PutPlan plan) {
                emitPutPlan(response, plan);
                replayHeldEvents();
            }

            @Override
            public void failed(Throwable error) {
                response.resumeRequestBody();
                events().error("severe.error_processing_put").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                replayHeldEvents();
            }
        });
    }

    /** Performs exists / createDirectories / AFC.open off the loop. */
    private PutPlan computePutPlan(StorageExecutor storage) throws IOException {
        PutPlan plan = new PutPlan();
        if (path == null || !bindCanonicalPath()) {
            plan.error = HttpStatus.BAD_REQUEST;
            return plan;
        }
        if (Files.exists(path) && Files.isDirectory(path)) {
            plan.error = HttpStatus.CONFLICT;
            return plan;
        }
        // RFC 4918 section 7: a write lock protects the resource's content
        // from a PUT that does not submit the lock token.
        if (!checkLockToken(path)) {
            plan.error = HttpStatus.LOCKED;
            return plan;
        }
        plan.existed = Files.exists(path);

        Path parentDir = path.getParent();
        if (parentDir != null && !Files.exists(parentDir)) {
            try {
                Files.createDirectories(parentDir);
            } catch (IOException e) {
                events().warn("warn.put_create_parent_dirs_failed")
                        .attr("path", String.valueOf(path))
                        .thrown(e).emit();
                plan.error = HttpStatus.CONFLICT;
                return plan;
            }
        }

        try {
            plan.channel = AsyncFile.open(storage, path,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            events().warn("warn.put_open_file_failed").attr("path", String.valueOf(path)).thrown(e).emit();
            plan.error = HttpStatus.FORBIDDEN;
        }
        return plan;
    }

    /** Applies a {@link PutPlan} on the loop and starts accepting the body. */
    private void emitPutPlan(HttpResponse response, PutPlan plan) {
        if (plan.error != null) {
            response.resumeRequestBody();
            sendError(response, plan.error);
            return;
        }

        fileExistedBeforePut = plan.existed;
        asyncWriteChannel = plan.channel;

        if (requestContentLength == 0) {
            response.resumeRequestBody();
            finalizePutRequest(response);
        } else {
            requestBodyExpected = true;
            response.resumeRequestBody();
        }
    }

    // delivers what was kept while the request could not yet take it
    private void replayHeldEvents() {
        List<Runnable> held = heldEvents;
        heldEvents = null;
        replay(held);
    }

    // an event run here may find the request holding again, and be kept
    private static void replay(List<Runnable> held) {
        if (held == null) {
            return;
        }
        for (Runnable event : held) {
            event.run();
        }
    }

    private void closeWriteChannel() {
        if (asyncWriteChannel != null) {
            try {
                asyncWriteChannel.close();
            } catch (IOException e) {
                events().warn("warn.error_closing_write_channel").thrown(e).emit();
            }
            asyncWriteChannel = null;
        }
    }

    private void finalizePutRequest(HttpResponse response) {
        if (putFinalized) {
            return;
        }
        putFinalized = true;

        closeWriteChannel();
        requestBodyExpected = false;

        HttpStatus status = fileExistedBeforePut ? HttpStatus.NO_CONTENT : HttpStatus.CREATED;

        response.status(status.code);
        response.longHeader("Content-Length", 0);
        end(response);

        events().info("info.put_completed").attr("path", String.valueOf(path)).emit();
    }

    // -------------------------------------------------------------------------
    // WebDAV Methods (RFC 4918)
    // -------------------------------------------------------------------------

    /** RFC 4918 section 9.1 - PROPFIND (allprop, propname, or named properties). */
    private void handlePropfind(final HttpResponse response) {
        if (path == null) {
            sendError(response, HttpStatus.BAD_REQUEST);
            return;
        }

        // Existence is checked inside the offloaded PropfindData gather;
        // do not Files.exists on the loop here.
        //
        // Always set up to consume a body -- whether one is actually
        // coming can't be decided here (see the pendingNoBodyAction
        // field comment). If none ever arrives, RFC 4918 section 9.1 says an
        // empty body means allprop.
        webdavParser = new WebDAVRequestParser();
        requestBodyExpected = true;
        pendingNoBodyAction = new Runnable() {
            @Override
            public void run() {
                webdavParser = null;
                sendPropfindResponse(response, WebDAVRequestParser.PropfindType.ALLPROP, null, null);
            }
        };
        // If a body does arrive, the response is sent from finalizeWebDAVRequest.
    }

    /**
     * RFC 4918 section 9.2 -- PROPPATCH (set/remove properties).
     * Dead properties are persisted via {@link DeadPropertyStore}.
     */
    private void handleProppatch(final HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }

        if (path == null) {
            sendError(response, HttpStatus.NOT_FOUND);
            return;
        }

        // RFC 4918 section 9.2 requires a body; if none ever arrives that's
        // genuinely a bad request -- but (see the pendingNoBodyAction
        // field comment) that can only be known once the stream closes
        // with no body ever having started, not from Content-Length.
        pendingNoBodyAction = new Runnable() {
            @Override
            public void run() {
                sendError(response, HttpStatus.BAD_REQUEST);
            }
        };

        // Exists + lock ETag checks run off the loop before accepting the body.
        response.pauseRequestBody();
        offload(response, new Callable<ProppatchPrep>() {
            @Override
            public ProppatchPrep call() {
                return computeProppatchPrep();
            }
        }, new StorageExecutor.Callback<ProppatchPrep>() {
            @Override
            public void completed(ProppatchPrep prep) {
                if (prep.error != null) {
                    // The request is answered here; the no-body default
                    // must not answer it a second time.
                    pendingNoBodyAction = null;
                    response.resumeRequestBody();
                    sendError(response, prep.error);
                    return;
                }
                pathIsDirectory = prep.isDirectory;
                webdavParser = new WebDAVRequestParser();
                requestBodyExpected = true;
                response.resumeRequestBody();
            }

            @Override
            public void failed(Throwable error) {
                pendingNoBodyAction = null;
                response.resumeRequestBody();
                events().error("severe.error_preparing_proppatch").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /**
     * Exists / lock prep for PROPPATCH, computed off the loop.
     */
    private static final class ProppatchPrep {
        HttpStatus error;
        boolean isDirectory;
    }

    private ProppatchPrep computeProppatchPrep() {
        ProppatchPrep prep = new ProppatchPrep();
        if (path == null || !bindCanonicalPath()) {
            prep.error = HttpStatus.NOT_FOUND;
            return prep;
        }
        if (!Files.exists(path)) {
            prep.error = HttpStatus.NOT_FOUND;
            return prep;
        }
        if (!checkLockToken(path)) {
            prep.error = HttpStatus.LOCKED;
            return prep;
        }
        prep.isDirectory = Files.isDirectory(path);
        return prep;
    }

    /**
     * Emits the response for a body-less write method (MKCOL/COPY/MOVE): a
     * bare success status (201/204/200) or, for any other status, an error.
     */
    private void emitWriteResult(HttpResponse response, HttpStatus status) {
        if (status == HttpStatus.CREATED || status == HttpStatus.NO_CONTENT
                || status == HttpStatus.OK) {
            response.status(status.code);
            end(response);
        } else {
            sendError(response, status);
        }
    }

    /** RFC 4918 section 9.3 - MKCOL (create collection). */
    private void handleMkcol(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }

        offload(response, new Callable<HttpStatus>() {
            @Override
            public HttpStatus call() {
                return computeMkcol();
            }
        }, new StorageExecutor.Callback<HttpStatus>() {
            @Override
            public void completed(HttpStatus status) {
                emitWriteResult(response, status);
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_mkcol").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /** Performs the blocking MKCOL work off the loop. */
    private HttpStatus computeMkcol() {
        if (path == null || !bindCanonicalPath()) {
            return HttpStatus.BAD_REQUEST;
        }
        if (Files.exists(path)) {
            return HttpStatus.METHOD_NOT_ALLOWED;
        }
        // Parent must exist
        Path parent = path.getParent();
        if (parent != null && !Files.exists(parent)) {
            return HttpStatus.CONFLICT;
        }
        // MKCOL must not have a body
        if (requestContentLength > 0) {
            return HttpStatus.UNSUPPORTED_MEDIA_TYPE;
        }
        try {
            Files.createDirectory(path);
            events().info("info.created_collection").attr("path", String.valueOf(path)).emit();
            return HttpStatus.CREATED;
        } catch (IOException e) {
            events().warn("warn.failed_create_collection").attr("path", String.valueOf(path)).thrown(e).emit();
            return HttpStatus.FORBIDDEN;
        }
    }

    /** RFC 4918 section 9.8 - COPY with Destination, Overwrite, Depth. */
    private void handleCopy(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }

        offload(response, new Callable<HttpStatus>() {
            @Override
            public HttpStatus call() throws IOException {
                return computeCopy();
            }
        }, new StorageExecutor.Callback<HttpStatus>() {
            @Override
            public void completed(HttpStatus status) {
                emitWriteResult(response, status);
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_copy").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /** Performs the blocking COPY work (incl. recursive copy) off the loop. */
    private HttpStatus computeCopy() throws IOException {
        if (path == null || !bindCanonicalPath() || !Files.exists(path)) {
            return HttpStatus.NOT_FOUND;
        }
        if (destination == null) {
            return HttpStatus.BAD_REQUEST;
        }
        Path destPath = resolveDestination(destination);
        if (destPath == null) {
            return HttpStatus.BAD_REQUEST;
        }
        // Check destination lock
        if (!checkLockToken(destPath)) {
            return HttpStatus.LOCKED;
        }
        boolean destExists = Files.exists(destPath);
        if (destExists && !overwrite) {
            return HttpStatus.PRECONDITION_FAILED;
        }

        try {
            if (Files.isDirectory(path)) {
                Path sourceReal = path.toRealPath();
                Path destReal = realPathAllowingMissing(destPath);
                if (depth != 0 && destReal.startsWith(sourceReal)) {
                    // RFC 4918 section 9.8.5: a collection cannot be
                    // copied into itself.
                    return HttpStatus.FORBIDDEN;
                }
                copyDirectory(path, destPath, depth,
                        new CopyGuard(sourceReal, destReal));
            } else {
                if (overwrite) {
                    Files.copy(path, destPath,
                            StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.copy(path, destPath);
                }
                if (deadPropertyStore != null) {
                    deadPropertyStore.copyProperties(path, destPath);
                }
            }
            events().info("info.copied")
                    .attr("path", String.valueOf(path))
                    .attr("dest_path", String.valueOf(destPath)).emit();
            return destExists ? HttpStatus.NO_CONTENT : HttpStatus.CREATED;
        } catch (IOException e) {
            events().warn("warn.failed_copy").attr("path", String.valueOf(path)).thrown(e).emit();
            return HttpStatus.FORBIDDEN;
        }
    }

    /** RFC 4918 section 9.9 - MOVE with Destination, Overwrite, lock checks. */
    private void handleMove(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }

        offload(response, new Callable<HttpStatus>() {
            @Override
            public HttpStatus call() throws IOException {
                return computeMove();
            }
        }, new StorageExecutor.Callback<HttpStatus>() {
            @Override
            public void completed(HttpStatus status) {
                emitWriteResult(response, status);
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_move").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /** Performs the blocking MOVE work (incl. recursive delete) off the loop. */
    private HttpStatus computeMove() throws IOException {
        if (path == null || !bindCanonicalPath() || !Files.exists(path)) {
            return HttpStatus.NOT_FOUND;
        }
        if (destination == null) {
            return HttpStatus.BAD_REQUEST;
        }
        // Check source lock
        if (!checkLockToken(path)) {
            return HttpStatus.LOCKED;
        }
        Path destPath = resolveDestination(destination);
        if (destPath == null) {
            return HttpStatus.BAD_REQUEST;
        }
        // Check destination lock
        if (!checkLockToken(destPath)) {
            return HttpStatus.LOCKED;
        }
        boolean destExists = Files.exists(destPath);
        if (destExists && !overwrite) {
            return HttpStatus.PRECONDITION_FAILED;
        }

        try {
            if (overwrite && destExists) {
                if (Files.isDirectory(destPath)) {
                    deleteDirectory(destPath);
                } else {
                    Files.delete(destPath);
                }
            }

            boolean srcIsDir = Files.isDirectory(path);

            Files.move(path, destPath);

            if (deadPropertyStore != null) {
                deadPropertyStore.moveProperties(path, destPath, srcIsDir);
            }

            events().info("info.moved")
                    .attr("path", String.valueOf(path))
                    .attr("dest_path", String.valueOf(destPath)).emit();
            return destExists ? HttpStatus.NO_CONTENT : HttpStatus.CREATED;
        } catch (IOException e) {
            events().warn("warn.failed_move").attr("path", String.valueOf(path)).thrown(e).emit();
            return HttpStatus.FORBIDDEN;
        }
    }

    /** RFC 4918 section 9.10 - LOCK (new lock or refresh). */
    private void handleLock(final HttpResponse response) throws IOException {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }

        if (path == null) {
            sendError(response, HttpStatus.BAD_REQUEST);
            return;
        }

        if (lockToken != null) {
            // RFC 4918 section 9.10.2 -- refresh: doesn't need a body, and
            // works the same whether or not the client happens to send
            // one, so (unlike the new-lock case below) there's no need
            // to wait and see whether one arrives.
            refreshLock(response);
            return;
        }

        // New lock request. RFC 4918 section 9.10: an empty body means a
        // default exclusive write lock -- but whether a body is
        // actually coming can only be known once the stream closes
        // with none having arrived (see the pendingNoBodyAction field
        // comment for why Content-Length can't be trusted here).
        webdavParser = new WebDAVRequestParser();
        requestBodyExpected = true;
        pendingNoBodyAction = new Runnable() {
            @Override
            public void run() {
                webdavParser = null;
                createLock(response, WebDAVLock.Scope.EXCLUSIVE, WebDAVLock.Type.WRITE, null);
            }
        };
    }

    /** RFC 4918 section 9.10.2 -- refreshes an existing lock named by the Lock-Token header. */
    private void refreshLock(final HttpResponse response) throws IOException {
        final String token = extractLockToken(lockToken);
        if (token == null) {
            sendError(response, HttpStatus.PRECONDITION_FAILED);
            return;
        }
        final long timeout = parseTimeout(HeaderFields.getValue(requestHeaders, DavConstants.HEADER_TIMEOUT));
        // With a shared lock root this reads and rewrites the lock's record
        offload(response, new Callable<WebDAVLock>() {
            @Override
            public WebDAVLock call() {
                return lockManager.refresh(path, token, timeout);
            }
        }, new StorageExecutor.Callback<WebDAVLock>() {
            @Override
            public void completed(WebDAVLock refreshed) {
                if (refreshed == null) {
                    sendError(response, HttpStatus.PRECONDITION_FAILED);
                    return;
                }
                try {
                    boolean isDir = requestPath != null && requestPath.endsWith("/");
                    sendLockResponse(response, refreshed, false, isDir);
                } catch (IOException e) {
                    events().error("severe.lock_response_error").thrown(e).emit();
                    sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                }
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_lock").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    /** RFC 4918 section 9.11 - UNLOCK by Lock-Token header. */
    private void handleUnlock(HttpResponse response) {
        if (!allowWrite) {
            sendError(response, HttpStatus.FORBIDDEN);
            return;
        }
        
        if (path == null || lockToken == null) {
            sendError(response, HttpStatus.BAD_REQUEST);
            return;
        }
        
        final String token = extractLockToken(lockToken);
        if (token == null) {
            sendError(response, HttpStatus.BAD_REQUEST);
            return;
        }

        // With a shared lock root this deletes the lock's record
        offload(response, new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(lockManager.unlock(path, token));
            }
        }, new StorageExecutor.Callback<Boolean>() {
            @Override
            public void completed(Boolean unlocked) {
                if (unlocked.booleanValue()) {
                    response.status(HttpStatus.NO_CONTENT.code);
                    end(response);
                    events().info("info.unlocked").attr("path", String.valueOf(path)).emit();
                } else {
                    sendError(response, HttpStatus.CONFLICT);
                }
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_lock").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    private void finalizeWebDAVRequest(HttpResponse response) throws IOException {
        WebDAVRequestParser.PropfindRequest propfind = webdavParser.getPropfindRequest();
        if (propfind != null) {
            sendPropfindResponse(response, propfind.type, propfind.properties, propfind.include);
            return;
        }
        
        WebDAVRequestParser.ProppatchRequest proppatch = webdavParser.getProppatchRequest();
        if (proppatch != null) {
            sendProppatchResponse(response, proppatch);
            return;
        }
        
        WebDAVRequestParser.LockRequest lockReq = webdavParser.getLockRequest();
        if (lockReq != null) {
            createLock(response, lockReq.scope, lockReq.type, lockReq.owner);
            return;
        }
        
        sendError(response, HttpStatus.BAD_REQUEST);
    }

    // -------------------------------------------------------------------------
    // WebDAV Response Generation
    // -------------------------------------------------------------------------

    /**
     * RFC 4918 section 9.1 -- 207 Multi-Status PROPFIND response, streamed.
     *
     * <p>The tree is walked a batch of resources at a time, off the loop;
     * each batch is written as XML and sent as it is produced, and the next
     * batch is not read until the transport can take more. Neither the walk
     * nor the response is ever held whole in memory, whatever the size of
     * the tree.
     */
    private void sendPropfindResponse(final HttpResponse response,
            final WebDAVRequestParser.PropfindType type,
            final List<WebDAVRequestParser.PropertyRef> requestedProps,
            final List<WebDAVRequestParser.PropertyRef> include) {
        propfindStream = new PropfindStream(response, type, requestedProps);
        propfindStream.begin();
    }

    /** How many resources a PROPFIND reads, writes and then waits to send at a time. */
    static final int PROPFIND_BATCH_SIZE = 64;

    /** Size of the XML writer's buffer: the largest chunk it sends on its own. */
    static final int XML_BUFFER_SIZE = 16 * 1024;

    /** The PROPFIND being streamed, so that a failed connection can stop it. */
    private PropfindStream propfindStream;

    /**
     * Stops a streamed response whose connection has failed: nothing more is
     * read from the file system or written.
     */
    @Override
    public void failed(Exception cause) {
        closeReadChannel();
        PropfindStream stream = propfindStream;
        if (stream != null) {
            stream.abort();
        }
    }

    /** Offers a buffer until it has all been taken, then goes on. */
    private static void writeThen(final HttpResponse response, final ByteBuffer data,
            final Runnable then) {
        if (data.hasRemaining()) {
            response.bodyContent(data);
        }
        if (!data.hasRemaining()) {
            then.run();
            return;
        }
        response.onWritable(new Runnable() {
            @Override
            public void run() {
                writeThen(response, data, then);
            }
        });
    }

    // the XML body of this handler's response, if it has one
    private XmlBody xmlBody;

    /** Ends the response once all of its body has been taken. */
    private void end(final HttpResponse response) {
        if (xmlBody == null) {
            response.endMessage();
            return;
        }
        xmlBody.whenDrained(new Runnable() {
            @Override
            public void run() {
                response.endMessage();
            }
        });
    }

    /**
     * The body of an XML response. The writer reuses its buffer, so what the
     * response has no room for is kept here; whatever generates the XML waits
     * for this to drain before going on, so it holds no more than one step's
     * output.
     */
    private static final class XmlBody implements WritableByteChannel {

        private final HttpResponse response;
        private final Queue<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
        private boolean open = true;

        XmlBody(HttpResponse response) {
            this.response = response;
        }

        @Override
        public int write(ByteBuffer src) {
            int n = src.remaining();
            if (unsent.isEmpty() && src.hasRemaining()) {
                response.bodyContent(src);
            }
            if (src.hasRemaining()) {
                ByteBuffer rest = ByteBuffer.allocate(src.remaining());
                rest.put(src);
                rest.flip();
                unsent.add(rest);
            }
            return n;
        }

        /** Offers what is kept; returns whether all of it has been taken. */
        boolean drain() {
            ByteBuffer next = unsent.peek();
            while (next != null) {
                response.bodyContent(next);
                if (next.hasRemaining()) {
                    return false;
                }
                unsent.remove();
                next = unsent.peek();
            }
            return true;
        }

        void whenDrained(final Runnable then) {
            if (drain()) {
                then.run();
                return;
            }
            response.onWritable(new Runnable() {
                @Override
                public void run() {
                    whenDrained(then);
                }
            });
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    /**
     * Starts an XML response whose body is sent in chunks as the writer fills
     * its buffer, with no Content-Length. Headers may still be added until the
     * first chunk goes out, which is not before the buffer is full or the
     * writer is closed.
     */
    private XMLWriter startXmlResponse(HttpResponse response, HttpStatus status)
            throws IOException {
        response.status(status.code);
        response.header("Content-Type", DavConstants.CONTENT_TYPE_XML);
        return new XMLWriter(xmlBody = new XmlBody(response), XML_BUFFER_SIZE);
    }

    /** One batch of PROPFIND resources, with what is read for them off the loop. */
    private static final class PropfindBatch {
        HttpStatus error;
        final List<Path> resources = new ArrayList<Path>();
        final Map<Path, BasicFileAttributes> attrs = new HashMap<Path, BasicFileAttributes>();
        final Map<Path, List<WebDAVLock>> locks = new HashMap<Path, List<WebDAVLock>>();
        boolean done;
    }

    /**
     * A depth-first walk of a PROPFIND tree that is advanced a batch at a
     * time, holding one open directory per level and nothing else. Resources
     * come out parent first, each once, in directory order; hidden entries
     * and links that lead out of the tree are left out. Used from the
     * storage pool, one batch at a time.
     */
    private final class PropfindWalker {

        private final class Frame {
            final DirectoryStream<Path> stream;
            final Iterator<Path> children;
            final int depthLeft;

            Frame(DirectoryStream<Path> stream, int depthLeft) {
                this.stream = stream;
                this.children = stream.iterator();
                this.depthLeft = depthLeft;
            }
        }

        private final Path root;
        private final int depth;
        private final List<Path> ancestors = new ArrayList<Path>();
        private final List<Frame> stack = new ArrayList<Frame>();
        private boolean rootReturned;
        private Path toDescend;
        private int toDescendDepth;
        private Path lookahead;
        private boolean closed;

        PropfindWalker(Path root, int depth) throws IOException {
            this.root = root;
            this.depth = depth;
            ancestors.add(root.toRealPath());
        }

        private void push(Path dir, int depthLeft) throws IOException {
            if (!dir.equals(root)) {
                ancestors.add(dir.toRealPath());
            }
            stack.add(new Frame(Files.newDirectoryStream(dir), depthLeft));
        }

        private void pop() throws IOException {
            Frame frame = stack.remove(stack.size() - 1);
            ancestors.remove(ancestors.size() - 1);
            frame.stream.close();
        }

        private Path advance() throws IOException {
            try {
                if (!rootReturned) {
                    rootReturned = true;
                    if (depth > 0 && Files.isDirectory(root)) {
                        toDescend = root;
                        toDescendDepth = depth;
                    }
                    return root;
                }
                while (true) {
                    if (toDescend != null) {
                        Path dir = toDescend;
                        toDescend = null;
                        push(dir, toDescendDepth);
                    }
                    if (stack.isEmpty()) {
                        return null;
                    }
                    Frame top = stack.get(stack.size() - 1);
                    if (!top.children.hasNext()) {
                        pop();
                        continue;
                    }
                    Path child = top.children.next();
                    if (child.getFileName().toString().startsWith(".")) {
                        continue; // hidden
                    }
                    if (Files.isSymbolicLink(child)
                            && !isSafeToFollowLink(child, ancestors, null)) {
                        logLinkLeftOut(child);
                        continue;
                    }
                    if (top.depthLeft > 1 && Files.isDirectory(child)) {
                        toDescend = child;
                        toDescendDepth = top.depthLeft - 1;
                    }
                    return child;
                }
            } catch (DirectoryIteratorException e) {
                throw e.getCause();
            }
        }

        /** Reads up to {@code max} more resources, with their attributes and locks. */
        synchronized PropfindBatch nextBatch(int max) throws IOException {
            PropfindBatch batch = new PropfindBatch();
            if (closed) {
                batch.done = true;
                return batch;
            }
            while (batch.resources.size() < max) {
                Path resource = lookahead != null ? lookahead : advance();
                lookahead = null;
                if (resource == null) {
                    batch.done = true;
                    break;
                }
                try {
                    batch.attrs.put(resource,
                            Files.readAttributes(resource, BasicFileAttributes.class));
                    batch.resources.add(resource);
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, MessageFormat.format(
                            L10N.getString("fine.propfind_skip_unreadable"), resource), e);
                    continue;
                }
                // Read the locks here: with a shared lock root each lookup is
                // file I/O, and the response is written on the loop.
                if (lockManager != null) {
                    batch.locks.put(resource, lockManager.getCoveringLocks(resource));
                }
            }
            if (!batch.done) {
                lookahead = advance();
                batch.done = lookahead == null;
            }
            if (batch.done) {
                closeStreams();
            }
            return batch;
        }

        private void closeStreams() {
            while (!stack.isEmpty()) {
                try {
                    pop();
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, L10N.getString("fine.propfind_close_directory"), e);
                }
            }
        }

        synchronized void close() {
            closed = true;
            closeStreams();
        }
    }

    /** One streamed PROPFIND response, driven from the loop a batch at a time. */
    private final class PropfindStream {

        private final HttpResponse response;
        private final WebDAVRequestParser.PropfindType type;
        private final List<WebDAVRequestParser.PropertyRef> requestedProps;
        private PropfindWalker walker;
        private XMLWriter xml;
        private boolean aborted;
        private boolean pumping;
        private boolean again;

        PropfindStream(HttpResponse response, WebDAVRequestParser.PropfindType type,
                List<WebDAVRequestParser.PropertyRef> requestedProps) {
            this.response = response;
            this.type = type;
            this.requestedProps = requestedProps;
        }

        void begin() {
            offload(response, new Callable<PropfindBatch>() {
                @Override
                public PropfindBatch call() throws IOException {
                    if (path == null || !bindCanonicalPath() || !Files.exists(path)) {
                        PropfindBatch missing = new PropfindBatch();
                        missing.error = HttpStatus.NOT_FOUND;
                        return missing;
                    }
                    walker = new PropfindWalker(path, depth);
                    return walker.nextBatch(PROPFIND_BATCH_SIZE);
                }
            }, new StorageExecutor.Callback<PropfindBatch>() {
                @Override
                public void completed(PropfindBatch batch) {
                    if (aborted) {
                        release();
                        return;
                    }
                    if (batch.error != null) {
                        propfindStream = null;
                        sendError(response, batch.error);
                        return;
                    }
                    try {
                        xml = startXmlResponse(response, HttpStatus.MULTI_STATUS);
                        davStart(xml, DavConstants.ELEM_MULTISTATUS);
                        xml.writeNamespace(DavConstants.PREFIX, DavConstants.NAMESPACE);
                    } catch (IOException e) {
                        fail(e);
                        return;
                    }
                    accept(batch);
                }

                @Override
                public void failed(Throwable error) {
                    events().error("severe.propfind_enumeration_error").thrown(error).emit();
                    release();
                    propfindStream = null;
                    sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                }
            });
        }

        /** Reads the next batch, once the transport can take more. */
        private void next() {
            if (aborted) {
                release();
                return;
            }
            if (pumping) {
                // reached again from inside a read that finished at once:
                // the loop below carries on, so the stack does not grow
                again = true;
                return;
            }
            pumping = true;
            try {
                do {
                    again = false;
                    fetch();
                } while (again && !aborted);
            } finally {
                pumping = false;
            }
        }

        private void fetch() {
            offload(response, new Callable<PropfindBatch>() {
                @Override
                public PropfindBatch call() throws IOException {
                    return walker.nextBatch(PROPFIND_BATCH_SIZE);
                }
            }, new StorageExecutor.Callback<PropfindBatch>() {
                @Override
                public void completed(PropfindBatch batch) {
                    accept(batch);
                }

                @Override
                public void failed(Throwable error) {
                    fail(error);
                }
            });
        }

        private void accept(final PropfindBatch batch) {
            if (aborted) {
                release();
                return;
            }
            final Map<Path, Map<String, DeadProperty>> dead =
                    new HashMap<Path, Map<String, DeadProperty>>();
            loadDeadProperties(batch, dead, new Runnable() {
                @Override
                public void run() {
                    write(batch, dead);
                }
            });
        }

        /** Loads the dead properties of a batch, in parallel, then runs {@code done} on the loop. */
        private void loadDeadProperties(PropfindBatch batch,
                final Map<Path, Map<String, DeadProperty>> dead, final Runnable done) {
            if (deadPropertyStore == null
                    || deadPropertyStore.getMode() == DeadPropertyStore.Mode.NONE
                    || batch.resources.isEmpty()) {
                done.run();
                return;
            }
            final AtomicInteger remaining = new AtomicInteger(batch.resources.size());
            for (int i = 0; i < batch.resources.size(); i++) {
                final Path resource = batch.resources.get(i);
                BasicFileAttributes attrs = batch.attrs.get(resource);
                boolean isDir = attrs != null && attrs.isDirectory();
                deadPropertyStore.getProperties(resource, Boolean.valueOf(isDir),
                        new DeadPropertyCallback() {
                            @Override
                            public void onProperties(Map<String, DeadProperty> props) {
                                if (props != null && !props.isEmpty()) {
                                    synchronized (dead) {
                                        dead.put(resource, props);
                                    }
                                }
                                if (remaining.decrementAndGet() == 0) {
                                    response.execute(done);
                                }
                            }

                            @Override
                            public void onError(String error) {
                                if (remaining.decrementAndGet() == 0) {
                                    response.execute(done);
                                }
                            }
                        });
            }
        }

        private void write(PropfindBatch batch, Map<Path, Map<String, DeadProperty>> dead) {
            writeFrom(0, batch, dead);
        }

        // one resource at a time, each taken before the next is written
        private void writeFrom(final int from, final PropfindBatch batch,
                final Map<Path, Map<String, DeadProperty>> dead) {
            if (aborted) {
                release();
                return;
            }
            try {
                for (int i = from; i < batch.resources.size(); i++) {
                    Path resource = batch.resources.get(i);
                    propfindLocks = batch.locks;
                    writeResourceResponse(xml, resource, type, requestedProps,
                            dead.get(resource), batch.attrs);
                    propfindLocks = null;
                    xml.flush();
                    if (!xmlBody.drain()) {
                        final int following = i + 1;
                        xmlBody.whenDrained(new Runnable() {
                            @Override
                            public void run() {
                                writeFrom(following, batch, dead);
                            }
                        });
                        return;
                    }
                }
                if (batch.done) {
                    davEnd(xml, DavConstants.ELEM_MULTISTATUS);
                    xml.close();
                    propfindStream = null;
                    end(response);
                    return;
                }
            } catch (IOException e) {
                fail(e);
                return;
            }
            xmlBody.whenDrained(new Runnable() {
                @Override
                public void run() {
                    response.onWritable(new Runnable() {
                        @Override
                        public void run() {
                            next();
                        }
                    });
                }
            });
        }

        /** The response has begun, so an error can only end it abruptly. */
        private void fail(Throwable error) {
            events().error("severe.propfind_response_error").thrown(error).emit();
            release();
            propfindStream = null;
            response.cancel();
        }

        void abort() {
            aborted = true;
            propfindStream = null;
            release();
        }

        /** Closes the walk's open directories, off the loop. */
        private void release() {
            final PropfindWalker w = walker;
            if (w == null) {
                return;
            }
            walker = null;
            offload(response, new Callable<Void>() {
                @Override
                public Void call() {
                    w.close();
                    return null;
                }
            }, new StorageExecutor.Callback<Void>() {
                @Override
                public void completed(Void result) {
                }

                @Override
                public void failed(Throwable error) {
                }
            });
        }
    }

    private void writeResourceResponse(XMLWriter xml, Path resource,
            WebDAVRequestParser.PropfindType type,
            List<WebDAVRequestParser.PropertyRef> requestedProps,
            Map<String, DeadProperty> deadProps,
            Map<Path, BasicFileAttributes> attrsMap)
            throws IOException {

        BasicFileAttributes attrs = attrsMap.get(resource);
        boolean isDir = attrs != null && attrs.isDirectory();

        davStart(xml, DavConstants.ELEM_RESPONSE);

        davStart(xml, DavConstants.ELEM_HREF);
        davText(xml, getHref(resource, isDir));
        davEnd(xml, DavConstants.ELEM_HREF);

        davStart(xml, DavConstants.ELEM_PROPSTAT);
        davStart(xml, DavConstants.ELEM_PROP);

        if (type == WebDAVRequestParser.PropfindType.PROPNAME) {
            writePropertyNames(xml, resource, deadProps);
        } else if (type == WebDAVRequestParser.PropfindType.PROP
                && requestedProps != null) {
            writeRequestedProperties(xml, resource, requestedProps,
                    deadProps, attrs);
        } else {
            writeAllProperties(xml, resource, deadProps, attrs);
        }

        davEnd(xml, DavConstants.ELEM_PROP);

        davStart(xml, DavConstants.ELEM_STATUS);
        davText(xml, "HTTP/1.1 200 OK");
        davEnd(xml, DavConstants.ELEM_STATUS);

        davEnd(xml, DavConstants.ELEM_PROPSTAT);
        davEnd(xml, DavConstants.ELEM_RESPONSE);
    }

    private void writePropertyNames(XMLWriter xml, Path resource,
            Map<String, DeadProperty> deadProps)
            throws IOException {
        Set<String> names = getLivePropertyNames();
        for (String name : names) {
            davEmpty(xml, name);
        }
        if (deadProps != null) {
            for (Map.Entry<String, DeadProperty> entry
                    : deadProps.entrySet()) {
                DeadProperty dp = entry.getValue();
                writeDeadPropertyElement(xml, dp, true);
            }
        }
    }

    /** RFC 4918 section 15 -- write all live + dead properties. */
    private void writeAllProperties(XMLWriter xml, Path resource,
            Map<String, DeadProperty> deadProps,
            BasicFileAttributes attrs)
            throws IOException {
        boolean isDir = attrs.isDirectory();

        davStartText(xml, DavConstants.PROP_CREATIONDATE,
                formatISO8601(attrs.creationTime().toMillis()));

        Path fileName = resource.getFileName();
        davStartText(xml, DavConstants.PROP_DISPLAYNAME,
                fileName != null ? fileName.toString() : "");

        if (!isDir) {
            davStartText(xml, DavConstants.PROP_GETCONTENTLENGTH,
                    String.valueOf(attrs.size()));
        }

        davStartText(xml, DavConstants.PROP_GETCONTENTTYPE,
                isDir
                        ? "httpd/unix-directory"
                        : getContentType(resource));

        davStartText(xml, DavConstants.PROP_GETETAG,
                "\"" + generateETag(resource, attrs) + "\"");

        davStartText(xml, DavConstants.PROP_GETLASTMODIFIED,
                dateFormat.format(
                        attrs.lastModifiedTime().toMillis()));

        davStart(xml, DavConstants.PROP_LOCKDISCOVERY);
        writeLockDiscovery(xml, resource, isDir);
        davEnd(xml, DavConstants.PROP_LOCKDISCOVERY);

        davStart(xml, DavConstants.PROP_RESOURCETYPE);
        if (isDir) {
            davEmpty(xml, DavConstants.ELEM_COLLECTION);
        }
        davEnd(xml, DavConstants.PROP_RESOURCETYPE);

        davStart(xml, DavConstants.PROP_SUPPORTEDLOCK);
        writeSupportedLock(xml);
        davEnd(xml, DavConstants.PROP_SUPPORTEDLOCK);

        if (aclEnabled) {
            writeAclProperties(xml);
        }

        if (deadProps != null) {
            for (Map.Entry<String, DeadProperty> entry
                    : deadProps.entrySet()) {
                writeDeadPropertyElement(xml, entry.getValue(), false);
            }
        }
    }

    private void writeRequestedProperties(XMLWriter xml, Path resource,
            List<WebDAVRequestParser.PropertyRef> props,
            Map<String, DeadProperty> deadProps,
            BasicFileAttributes attrs)
            throws IOException {
        boolean isDir = attrs != null && attrs.isDirectory();

        for (int i = 0; i < props.size(); i++) {
            WebDAVRequestParser.PropertyRef prop = props.get(i);
            String ns = prop.namespaceURI;
            String name = prop.localName;

            if (DavConstants.NAMESPACE.equals(ns)) {
                if (DavConstants.PROP_CREATIONDATE.equals(name)) {
                    davStartText(xml, name,
                            formatISO8601(
                                    attrs.creationTime().toMillis()));
                } else if (DavConstants.PROP_DISPLAYNAME
                        .equals(name)) {
                    Path fileName = resource.getFileName();
                    davStartText(xml, name,
                            fileName != null
                                    ? fileName.toString() : "");
                } else if (DavConstants.PROP_GETCONTENTLENGTH
                        .equals(name)) {
                    if (!isDir) {
                        davStartText(xml, name,
                                String.valueOf(attrs.size()));
                    }
                } else if (DavConstants.PROP_GETCONTENTTYPE
                        .equals(name)) {
                    davStartText(xml, name,
                            isDir
                                    ? "httpd/unix-directory"
                                    : getContentType(resource));
                } else if (DavConstants.PROP_GETETAG.equals(name)) {
                    davStartText(xml, name,
                            "\"" + generateETag(resource, attrs)
                                    + "\"");
                } else if (DavConstants.PROP_GETLASTMODIFIED
                        .equals(name)) {
                    davStartText(xml, name,
                            dateFormat.format(
                                    attrs.lastModifiedTime()
                                            .toMillis()));
                } else if (DavConstants.PROP_LOCKDISCOVERY
                        .equals(name)) {
                    davStart(xml, name);
                    writeLockDiscovery(xml, resource, isDir);
                    davEnd(xml, name);
                } else if (DavConstants.PROP_RESOURCETYPE
                        .equals(name)) {
                    davStart(xml, name);
                    if (isDir) {
                        davEmpty(xml,
                                DavConstants.ELEM_COLLECTION);
                    }
                    davEnd(xml, name);
                } else if (DavConstants.PROP_SUPPORTEDLOCK
                        .equals(name)) {
                    davStart(xml, name);
                    writeSupportedLock(xml);
                    davEnd(xml, name);
                } else if (aclEnabled && DavConstants.PROP_OWNER.equals(name)) {
                    davEmpty(xml, name);
                } else if (aclEnabled && DavConstants.PROP_GROUP.equals(name)) {
                    davEmpty(xml, name);
                } else if (aclEnabled && DavConstants.PROP_SUPPORTED_PRIVILEGE_SET.equals(name)) {
                    davStart(xml, name);
                    writeSupportedPrivilegeSet(xml);
                    davEnd(xml, name);
                } else if (aclEnabled && DavConstants.PROP_CURRENT_USER_PRIVILEGE_SET.equals(name)) {
                    davStart(xml, name);
                    writeCurrentUserPrivilegeSet(xml);
                    davEnd(xml, name);
                } else if (aclEnabled && DavConstants.PROP_ACL.equals(name)) {
                    davStart(xml, name);
                    writeAcl(xml);
                    davEnd(xml, name);
                } else if (aclEnabled && DavConstants.PROP_PRINCIPAL_COLLECTION_SET.equals(name)) {
                    davEmpty(xml, name);
                }
            } else {
                String key = DeadProperty.makeKey(
                        ns != null ? ns : "", name);
                if (deadProps != null
                        && deadProps.containsKey(key)) {
                    writeDeadPropertyElement(xml,
                            deadProps.get(key), false);
                } else {
                    if (ns != null && !ns.isEmpty()) {
                        xml.writeStartElement(ns, name);
                    } else {
                        xml.writeStartElement(name);
                    }
                    xml.writeEndElement();
                }
            }
        }
    }

    /**
     * Writes a dead property element to the XML response.
     *
     * @param xml the XMLWriter
     * @param dp the dead property
     * @param nameOnly true for propname responses (empty element)
     */
    private void writeDeadPropertyElement(XMLWriter xml,
            DeadProperty dp, boolean nameOnly)
            throws IOException {
        String ns = dp.getNamespaceURI();
        String name = dp.getLocalName();
        if (ns != null && !ns.isEmpty()) {
            xml.writeStartElement(ns, name);
        } else {
            xml.writeStartElement(name);
        }
        if (!nameOnly && dp.getValue() != null) {
            xml.writeCharacters(dp.getValue());
        }
        xml.writeEndElement();
    }

    /** RFC 4918 section 15.8 -- lockdiscovery property (active locks). */
    private void writeLockDiscovery(XMLWriter xml, Path resource,
            boolean isDir) throws IOException {
        List<WebDAVLock> locks = propfindLocks != null ? propfindLocks.get(resource) : null;
        if (locks == null) {
            locks = lockManager.getCoveringLocks(resource);
        }
        for (WebDAVLock lock : locks) {
            davStart(xml, DavConstants.ELEM_ACTIVELOCK);
            
            davStart(xml, DavConstants.ELEM_LOCKTYPE);
            davEmpty(xml, DavConstants.ELEM_WRITE);
            davEnd(xml, DavConstants.ELEM_LOCKTYPE);
            
            davStart(xml, DavConstants.ELEM_LOCKSCOPE);
            davEmpty(xml, lock.getScope() == WebDAVLock.Scope.EXCLUSIVE
                    ? DavConstants.ELEM_EXCLUSIVE : DavConstants.ELEM_SHARED);
            davEnd(xml, DavConstants.ELEM_LOCKSCOPE);
            
            davStartText(xml, DavConstants.ELEM_DEPTH,
                    lock.getDepth() == DavConstants.DEPTH_INFINITY
                            ? "infinity" : String.valueOf(lock.getDepth()));
            
            if (lock.getOwner() != null) {
                davStartText(xml, DavConstants.ELEM_OWNER, lock.getOwner());
            }
            
            long remaining = lock.getRemainingTimeoutSeconds();
            davStartText(xml, DavConstants.ELEM_TIMEOUT,
                    remaining < 0 ? "Infinite" : "Second-" + remaining);
            
            davStart(xml, DavConstants.ELEM_LOCKTOKEN);
            davStartText(xml, DavConstants.ELEM_HREF, lock.getToken());
            davEnd(xml, DavConstants.ELEM_LOCKTOKEN);
            
            // Ancestor covering locks are collections; same-path uses isDir.
            Path lockPath = lock.getPath();
            boolean lockIsDir = lockPath.equals(resource) ? isDir : true;
            davStart(xml, DavConstants.ELEM_LOCKROOT);
            davStartText(xml, DavConstants.ELEM_HREF,
                    getHref(lockPath, lockIsDir));
            davEnd(xml, DavConstants.ELEM_LOCKROOT);
            
            davEnd(xml, DavConstants.ELEM_ACTIVELOCK);
        }
    }

    /** RFC 4918 section 15.10 - supportedlock property (exclusive + shared write). */
    private void writeSupportedLock(XMLWriter xml) throws IOException {
        // Exclusive write lock
        davStart(xml, DavConstants.ELEM_LOCKENTRY);
        davStart(xml, DavConstants.ELEM_LOCKSCOPE);
        davEmpty(xml, DavConstants.ELEM_EXCLUSIVE);
        davEnd(xml, DavConstants.ELEM_LOCKSCOPE);
        davStart(xml, DavConstants.ELEM_LOCKTYPE);
        davEmpty(xml, DavConstants.ELEM_WRITE);
        davEnd(xml, DavConstants.ELEM_LOCKTYPE);
        davEnd(xml, DavConstants.ELEM_LOCKENTRY);
        
        // Shared write lock
        davStart(xml, DavConstants.ELEM_LOCKENTRY);
        davStart(xml, DavConstants.ELEM_LOCKSCOPE);
        davEmpty(xml, DavConstants.ELEM_SHARED);
        davEnd(xml, DavConstants.ELEM_LOCKSCOPE);
        davStart(xml, DavConstants.ELEM_LOCKTYPE);
        davEmpty(xml, DavConstants.ELEM_WRITE);
        davEnd(xml, DavConstants.ELEM_LOCKTYPE);
        davEnd(xml, DavConstants.ELEM_LOCKENTRY);
    }

    private static void davStart(XMLWriter xml, String localName)
            throws IOException {
        xml.writeStartElement(DavConstants.PREFIX, localName, DavConstants.NAMESPACE);
    }

    private static void davEnd(XMLWriter xml, String localName)
            throws IOException {
        xml.writeEndElement();
    }

    private static void davEmpty(XMLWriter xml, String localName)
            throws IOException {
        davStart(xml, localName);
        davEnd(xml, localName);
    }

    private static void davText(XMLWriter xml, String text)
            throws IOException {
        xml.writeCharacters(text);
    }

    private static void davStartText(XMLWriter xml, String localName,
            String text) throws IOException {
        davStart(xml, localName);
        davText(xml, text);
        davEnd(xml, localName);
    }

    /**
     * RFC 4918 section 9.2 -- 207 Multi-Status PROPPATCH response.
     * Applies each property update via {@link DeadPropertyStore}
     * and returns per-property status.
     */
    private void sendProppatchResponse(final HttpResponse response,
            final WebDAVRequestParser.ProppatchRequest proppatch)
            throws IOException {
        if (deadPropertyStore == null
                || deadPropertyStore.getMode()
                        == DeadPropertyStore.Mode.NONE) {
            sendProppatchForbidden(response, proppatch);
            return;
        }
        applyProppatchUpdate(response, proppatch, 0,
                new ArrayList<Boolean>());
    }

    /**
     * Applies PROPPATCH updates one at a time (async chain),
     * collecting per-property success/failure results.
     */
    private void applyProppatchUpdate(
            final HttpResponse response,
            final WebDAVRequestParser.ProppatchRequest proppatch,
            final int index,
            final List<Boolean> results) {
        if (index >= proppatch.updates.size()) {
            sendProppatchResult(response, proppatch, results);
            return;
        }

        final WebDAVRequestParser.PropertyUpdate update =
                proppatch.updates.get(index);
        String ns = update.namespaceURI != null
                ? update.namespaceURI : "";
        String name = update.localName;

        if (DavConstants.NAMESPACE.equals(ns)
                && getLivePropertyNames().contains(name)) {
            results.add(Boolean.FALSE);
            applyProppatchUpdate(response, proppatch, index + 1,
                    results);
            return;
        }

        if (update.operation
                == WebDAVRequestParser.PropPatchOp.REMOVE) {
            deadPropertyStore.removeProperty(path,
                    Boolean.valueOf(pathIsDirectory), ns, name,
                    new DeadPropertyCallback() {
                        @Override
                        public void onProperties(
                                Map<String, DeadProperty> props) {
                            results.add(Boolean.TRUE);
                            applyProppatchUpdate(response, proppatch,
                                    index + 1, results);
                        }

                        @Override
                        public void onError(String error) {
                            results.add(Boolean.FALSE);
                            applyProppatchUpdate(response, proppatch,
                                    index + 1, results);
                        }
                    });
        } else {
            deadPropertyStore.setProperty(path,
                    Boolean.valueOf(pathIsDirectory), ns, name,
                    update.value, update.isXML,
                    new DeadPropertyCallback() {
                        @Override
                        public void onProperties(
                                Map<String, DeadProperty> props) {
                            results.add(Boolean.TRUE);
                            applyProppatchUpdate(response, proppatch,
                                    index + 1, results);
                        }

                        @Override
                        public void onError(String error) {
                            results.add(Boolean.FALSE);
                            applyProppatchUpdate(response, proppatch,
                                    index + 1, results);
                        }
                    });
        }
    }

    private void sendProppatchResult(HttpResponse response,
            WebDAVRequestParser.ProppatchRequest proppatch,
            List<Boolean> results) {
        try {
            XMLWriter xml = startXmlResponse(response, HttpStatus.MULTI_STATUS);

            davStart(xml, DavConstants.ELEM_MULTISTATUS);
            xml.writeNamespace(DavConstants.PREFIX,
                    DavConstants.NAMESPACE);

            davStart(xml, DavConstants.ELEM_RESPONSE);
            davStartText(xml, DavConstants.ELEM_HREF,
                    getHref(path, pathIsDirectory));

            List<Integer> okIndices = new ArrayList<Integer>();
            List<Integer> failIndices = new ArrayList<Integer>();
            for (int i = 0; i < results.size(); i++) {
                if (results.get(i).booleanValue()) {
                    okIndices.add(i);
                } else {
                    failIndices.add(i);
                }
            }

            if (!okIndices.isEmpty()) {
                davStart(xml, DavConstants.ELEM_PROPSTAT);
                davStart(xml, DavConstants.ELEM_PROP);
                for (int i = 0; i < okIndices.size(); i++) {
                    writePropElement(xml,
                            proppatch.updates.get(
                                    okIndices.get(i).intValue()));
                }
                davEnd(xml, DavConstants.ELEM_PROP);
                davStartText(xml, DavConstants.ELEM_STATUS,
                        "HTTP/1.1 200 OK");
                davEnd(xml, DavConstants.ELEM_PROPSTAT);
            }

            if (!failIndices.isEmpty()) {
                davStart(xml, DavConstants.ELEM_PROPSTAT);
                davStart(xml, DavConstants.ELEM_PROP);
                for (int i = 0; i < failIndices.size(); i++) {
                    writePropElement(xml,
                            proppatch.updates.get(
                                    failIndices.get(i).intValue()));
                }
                davEnd(xml, DavConstants.ELEM_PROP);
                davStartText(xml, DavConstants.ELEM_STATUS,
                        "HTTP/1.1 403 Forbidden");
                davEnd(xml, DavConstants.ELEM_PROPSTAT);
            }

            davEnd(xml, DavConstants.ELEM_RESPONSE);
            davEnd(xml, DavConstants.ELEM_MULTISTATUS);
            xml.close();

            end(response);
        } catch (IOException e) {
            events().error("severe.proppatch_response_error").thrown(e).emit();
        }
    }

    private void writePropElement(XMLWriter xml,
            WebDAVRequestParser.PropertyUpdate update)
            throws IOException {
        String ns = update.namespaceURI != null
                && !update.namespaceURI.isEmpty()
                ? update.namespaceURI : "";
        if (DavConstants.NAMESPACE.equals(ns)) {
            xml.writeStartElement(DavConstants.PREFIX,
                    update.localName, ns);
        } else if (!ns.isEmpty()) {
            xml.writeStartElement(ns, update.localName);
        } else {
            xml.writeStartElement(update.localName);
        }
        xml.writeEndElement();
    }

    /** Fallback when dead property store is not available. */
    private void sendProppatchForbidden(HttpResponse response,
            WebDAVRequestParser.ProppatchRequest proppatch)
            throws IOException {
        XMLWriter xml = startXmlResponse(response, HttpStatus.MULTI_STATUS);

        davStart(xml, DavConstants.ELEM_MULTISTATUS);
        xml.writeNamespace(DavConstants.PREFIX,
                DavConstants.NAMESPACE);

        davStart(xml, DavConstants.ELEM_RESPONSE);
        davStartText(xml, DavConstants.ELEM_HREF,
                getHref(path, pathIsDirectory));

        davStart(xml, DavConstants.ELEM_PROPSTAT);
        davStart(xml, DavConstants.ELEM_PROP);
        for (WebDAVRequestParser.PropertyUpdate update
                : proppatch.updates) {
            writePropElement(xml, update);
        }
        davEnd(xml, DavConstants.ELEM_PROP);
        davStartText(xml, DavConstants.ELEM_STATUS,
                "HTTP/1.1 403 Forbidden");
        davEnd(xml, DavConstants.ELEM_PROPSTAT);
        davEnd(xml, DavConstants.ELEM_RESPONSE);
        davEnd(xml, DavConstants.ELEM_MULTISTATUS);
        xml.close();

        end(response);
    }

    /**
     * Outcome of LOCK createFile + lockManager.lock, computed off the loop.
     */
    private static final class LockPlan {
        HttpStatus error;
        WebDAVLock lock;
        boolean created;
        boolean isDirectory;
    }

    /** RFC 4918 section 9.10 - create lock; section 7.3 - lock-null resource creation. */
    private void createLock(HttpResponse response, WebDAVLock.Scope scope,
            WebDAVLock.Type type, String owner) {
        final long timeout = parseTimeout(
                HeaderFields.getValue(requestHeaders, DavConstants.HEADER_TIMEOUT));
        final WebDAVLock.Scope lockScope = scope;
        final WebDAVLock.Type lockType = type;
        final String lockOwner = owner;

        offload(response, new Callable<LockPlan>() {
            @Override
            public LockPlan call() throws IOException {
                return computeLockPlan(lockScope, lockType, lockOwner, timeout);
            }
        }, new StorageExecutor.Callback<LockPlan>() {
            @Override
            public void completed(LockPlan plan) {
                if (plan.error != null) {
                    sendError(response, plan.error);
                    return;
                }
                pathIsDirectory = plan.isDirectory;
                try {
                    sendLockResponse(response, plan.lock, plan.created,
                            plan.isDirectory);
                } catch (IOException e) {
                    events().error("severe.lock_response_error").thrown(e).emit();
                    sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
                }
            }

            @Override
            public void failed(Throwable error) {
                events().error("severe.error_processing_lock").thrown(error).emit();
                sendError(response, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        });
    }

    private LockPlan computeLockPlan(WebDAVLock.Scope scope,
            WebDAVLock.Type type, String owner, long timeout)
            throws IOException {
        LockPlan plan = new LockPlan();
        if (path == null || !bindCanonicalPath()) {
            plan.error = HttpStatus.BAD_REQUEST;
            return plan;
        }
        // Create empty file if it doesn't exist (lock-null resource)
        if (!Files.exists(path)) {
            Files.createFile(path);
            plan.created = true;
            plan.isDirectory = false;
        } else {
            plan.isDirectory = Files.isDirectory(path);
        }

        WebDAVLock lock = lockManager.lock(path, scope, type, depth, owner,
                timeout);
        if (lock == null) {
            plan.error = HttpStatus.LOCKED;
            return plan;
        }
        plan.lock = lock;
        return plan;
    }

    private void sendLockResponse(HttpResponse response, WebDAVLock lock,
            boolean created, boolean isDirectory) throws IOException {
        XMLWriter xml = startXmlResponse(response, (created ? HttpStatus.CREATED : HttpStatus.OK));
        response.header(DavConstants.HEADER_LOCK_TOKEN, "<" + lock.getToken() + ">");
        
        davStart(xml, DavConstants.ELEM_PROP);
        xml.writeNamespace(DavConstants.PREFIX, DavConstants.NAMESPACE);
        
        davStart(xml, DavConstants.PROP_LOCKDISCOVERY);
        
        davStart(xml, DavConstants.ELEM_ACTIVELOCK);
        
        davStart(xml, DavConstants.ELEM_LOCKTYPE);
        davEmpty(xml, DavConstants.ELEM_WRITE);
        davEnd(xml, DavConstants.ELEM_LOCKTYPE);
        
        davStart(xml, DavConstants.ELEM_LOCKSCOPE);
        davEmpty(xml, lock.getScope() == WebDAVLock.Scope.EXCLUSIVE
                ? DavConstants.ELEM_EXCLUSIVE : DavConstants.ELEM_SHARED);
        davEnd(xml, DavConstants.ELEM_LOCKSCOPE);
        
        davStartText(xml, DavConstants.ELEM_DEPTH,
                lock.getDepth() == DavConstants.DEPTH_INFINITY
                        ? "infinity" : String.valueOf(lock.getDepth()));
        
        if (lock.getOwner() != null) {
            davStartText(xml, DavConstants.ELEM_OWNER, lock.getOwner());
        }
        
        long remaining = lock.getRemainingTimeoutSeconds();
        davStartText(xml, DavConstants.ELEM_TIMEOUT,
                remaining < 0 ? "Infinite" : "Second-" + remaining);
        
        davStart(xml, DavConstants.ELEM_LOCKTOKEN);
        davStartText(xml, DavConstants.ELEM_HREF, lock.getToken());
        davEnd(xml, DavConstants.ELEM_LOCKTOKEN);
        
        davStart(xml, DavConstants.ELEM_LOCKROOT);
        davStartText(xml, DavConstants.ELEM_HREF,
                getHref(lock.getPath(), isDirectory));
        davEnd(xml, DavConstants.ELEM_LOCKROOT);
        
        davEnd(xml, DavConstants.ELEM_ACTIVELOCK);
        davEnd(xml, DavConstants.PROP_LOCKDISCOVERY);
        davEnd(xml, DavConstants.ELEM_PROP);
        xml.close();
        
        end(response);
        events().info("info.locked")
                .attr("path", String.valueOf(path))
                .attr("token", lock.getToken()).emit();
    }

    // -------------------------------------------------------------------------
    // WebDAV Utilities
    // -------------------------------------------------------------------------

    private Set<String> getLivePropertyNames() {
        Set<String> names = new HashSet<String>();
        names.add(DavConstants.PROP_CREATIONDATE);
        names.add(DavConstants.PROP_DISPLAYNAME);
        names.add(DavConstants.PROP_GETCONTENTLENGTH);
        names.add(DavConstants.PROP_GETCONTENTTYPE);
        names.add(DavConstants.PROP_GETETAG);
        names.add(DavConstants.PROP_GETLASTMODIFIED);
        names.add(DavConstants.PROP_LOCKDISCOVERY);
        names.add(DavConstants.PROP_RESOURCETYPE);
        names.add(DavConstants.PROP_SUPPORTEDLOCK);
        if (aclEnabled) {
            names.add(DavConstants.PROP_OWNER);
            names.add(DavConstants.PROP_GROUP);
            names.add(DavConstants.PROP_SUPPORTED_PRIVILEGE_SET);
            names.add(DavConstants.PROP_CURRENT_USER_PRIVILEGE_SET);
            names.add(DavConstants.PROP_ACL);
            names.add(DavConstants.PROP_PRINCIPAL_COLLECTION_SET);
        }
        return names;
    }

    // -------------------------------------------------------------------------
    // RFC 3744 (WebDAV ACL)
    // -------------------------------------------------------------------------

    /** Every RFC 3744 section 9 privilege this server evaluates (DAV:all and DAV:write are aggregates, handled separately by {@link #hasPrivilege}). */
    private static final String[] LEAF_PRIVILEGES = {
        DavConstants.PRIV_READ,
        DavConstants.PRIV_WRITE_PROPERTIES,
        DavConstants.PRIV_WRITE_CONTENT,
        DavConstants.PRIV_UNLOCK,
        DavConstants.PRIV_READ_ACL,
        DavConstants.PRIV_READ_CURRENT_USER_PRIVILEGE_SET,
        DavConstants.PRIV_WRITE_ACL,
        DavConstants.PRIV_BIND,
        DavConstants.PRIV_UNBIND,
    };

    /**
     * Checks a single (non-aggregate) privilege against {@link #realm},
     * as the role {@code "webdav:" + privilegeLocalName}
     * ({@link DavConstants#ROLE_PREFIX}) -- or, as a shortcut for an
     * administrator role, whether the principal holds {@code
     * DAV:all}'s own role ({@code "webdav:all"}) regardless of which
     * specific privilege was asked about.
     */
    private boolean hasPrivilege(String username, String privilegeLocalName) {
        if (username == null) {
            return false;
        }
        return grantedRoles.contains(DavConstants.ELEM_ALL)
                || grantedRoles.contains(privilegeLocalName);
    }

    /**
     * Asks the realm, one role at a time, which of the {@code webdav:}
     * privilege roles {@code username} holds, recording the local names in
     * {@link #grantedRoles}, then runs {@code done}. Fails closed: a failed
     * lookup grants nothing.
     */
    private void resolvePrivilegeRoles(final String username, final Runnable done) {
        final List<String> names = new ArrayList<String>();
        names.add(DavConstants.ELEM_ALL);
        names.add(DavConstants.ELEM_WRITE);
        for (String privilege : LEAF_PRIVILEGES) {
            names.add(privilege);
        }
        new Runnable() {
            private int next;

            @Override
            public void run() {
                if (next >= names.size()) {
                    done.run();
                    return;
                }
                final String name = names.get(next++);
                final Runnable step = this;
                realm.isUserInRole(username, DavConstants.ROLE_PREFIX + name,
                        new RealmCallback<Boolean>() {
                    @Override
                    public void completed(Boolean result) {
                        if (Boolean.TRUE.equals(result)) {
                            grantedRoles.add(name);
                        }
                        step.run();
                    }

                    @Override
                    public void failed(Throwable cause) {
                        step.run();
                    }
                });
            }
        }.run();
    }

    /**
     * DAV:write (section 9.2) aggregates write-properties/write-content/bind/
     * unbind -- granted either directly (the {@code webdav:write} role,
     * a shortcut so a deployer doesn't have to assign all four
     * sub-privilege roles individually) or by holding every one of the
     * four sub-privileges.
     */
    private boolean hasWritePrivilege(String username) {
        if (hasPrivilege(username, DavConstants.ELEM_WRITE)) {
            return true;
        }
        return hasPrivilege(username, DavConstants.PRIV_WRITE_PROPERTIES)
                && hasPrivilege(username, DavConstants.PRIV_WRITE_CONTENT)
                && hasPrivilege(username, DavConstants.PRIV_BIND)
                && hasPrivilege(username, DavConstants.PRIV_UNBIND);
    }

    /** Writes {@code <D:privilege><D:localName/></D:privilege>}. */
    private void writePrivilege(XMLWriter xml, String localName) throws IOException {
        davStart(xml, DavConstants.ELEM_PRIVILEGE);
        davEmpty(xml, localName);
        davEnd(xml, DavConstants.ELEM_PRIVILEGE);
    }

    /** RFC 3744 section 5.4 -- the privileges {@link #principal} actually holds on this resource. */
    private void writeCurrentUserPrivilegeSet(XMLWriter xml) throws IOException {
        String username = (principal != null) ? principal.getName() : null;
        if (hasPrivilege(username, DavConstants.ELEM_ALL)) {
            writePrivilege(xml, DavConstants.ELEM_ALL);
            return;
        }
        if (hasWritePrivilege(username)) {
            writePrivilege(xml, DavConstants.ELEM_WRITE);
        }
        for (int i = 0; i < LEAF_PRIVILEGES.length; i++) {
            String privilege = LEAF_PRIVILEGES[i];
            if (hasPrivilege(username, privilege)) {
                writePrivilege(xml, privilege);
            }
        }
    }

    /**
     * RFC 3744 section 5.5 -- this server can only meaningfully describe the
     * requesting principal's own access (it has no way to enumerate
     * every principal a {@link Realm} knows about to build a complete
     * ACL), so the response contains at most a single ACE for {@code
     * DAV:authenticated}, granting exactly the privileges
     * {@link #writeCurrentUserPrivilegeSet} reports for the current
     * request. An unauthenticated request gets an empty {@code
     * DAV:acl} -- RFC 3744 doesn't require every resource to have a
     * non-empty ACL.
     */
    private void writeAcl(XMLWriter xml) throws IOException {
        if (principal == null) {
            return;
        }
        String username = principal.getName();
        List<String> granted = new ArrayList<String>();
        if (hasPrivilege(username, DavConstants.ELEM_ALL)) {
            granted.add(DavConstants.ELEM_ALL);
        } else {
            if (hasWritePrivilege(username)) {
                granted.add(DavConstants.ELEM_WRITE);
            }
            for (int i = 0; i < LEAF_PRIVILEGES.length; i++) {
                String privilege = LEAF_PRIVILEGES[i];
                if (hasPrivilege(username, privilege)) {
                    granted.add(privilege);
                }
            }
        }
        if (granted.isEmpty()) {
            return;
        }
        davStart(xml, DavConstants.ELEM_ACE);
        davStart(xml, DavConstants.ELEM_PRINCIPAL);
        davEmpty(xml, DavConstants.ELEM_AUTHENTICATED);
        davEnd(xml, DavConstants.ELEM_PRINCIPAL);
        davStart(xml, DavConstants.ELEM_GRANT);
        for (int i = 0; i < granted.size(); i++) {
            writePrivilege(xml, granted.get(i));
        }
        davEnd(xml, DavConstants.ELEM_GRANT);
        davEnd(xml, DavConstants.ELEM_ACE);
    }

    /**
     * RFC 3744 section 5.3 -- the static tree of privileges this server
     * evaluates at all, independent of any one principal's actual
     * grants (see {@link #writeCurrentUserPrivilegeSet}/{@link #writeAcl}
     * for those).
     */
    private void writeSupportedPrivilegeSet(XMLWriter xml) throws IOException {
        davStart(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
        writePrivilege(xml, DavConstants.ELEM_ALL);
        davEmpty(xml, DavConstants.ELEM_ABSTRACT);
        davStartText(xml, DavConstants.ELEM_DESCRIPTION, "All privileges");

        davStart(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
        writePrivilege(xml, DavConstants.PRIV_READ);
        davStartText(xml, DavConstants.ELEM_DESCRIPTION, "Read");
        writeAbstractSupportedPrivilege(xml, DavConstants.PRIV_READ_ACL, "Read ACL");
        writeAbstractSupportedPrivilege(xml, DavConstants.PRIV_READ_CURRENT_USER_PRIVILEGE_SET,
                "Read current user privilege set");
        davEnd(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);

        davStart(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
        writePrivilege(xml, DavConstants.ELEM_WRITE);
        davStartText(xml, DavConstants.ELEM_DESCRIPTION, "Write");
        writeSupportedPrivilege(xml, DavConstants.PRIV_WRITE_PROPERTIES, "Write properties");
        writeSupportedPrivilege(xml, DavConstants.PRIV_WRITE_CONTENT, "Write content");
        writeSupportedPrivilege(xml, DavConstants.PRIV_BIND, "Add member (bind)");
        writeSupportedPrivilege(xml, DavConstants.PRIV_UNBIND, "Remove member (unbind)");
        writeAbstractSupportedPrivilege(xml, DavConstants.PRIV_WRITE_ACL, "Write ACL");
        writeSupportedPrivilege(xml, DavConstants.PRIV_UNLOCK, "Unlock");
        davEnd(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);

        davEnd(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
    }

    private void writeSupportedPrivilege(XMLWriter xml, String localName, String description) throws IOException {
        davStart(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
        writePrivilege(xml, localName);
        davStartText(xml, DavConstants.ELEM_DESCRIPTION, description);
        davEnd(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
    }

    /** RFC 3744 section 9: an "abstract" privilege can't be directly ACE-granted/denied -- only via one of its aggregates. */
    private void writeAbstractSupportedPrivilege(XMLWriter xml, String localName, String description)
            throws IOException {
        davStart(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
        writePrivilege(xml, localName);
        davEmpty(xml, DavConstants.ELEM_ABSTRACT);
        davStartText(xml, DavConstants.ELEM_DESCRIPTION, description);
        davEnd(xml, DavConstants.ELEM_SUPPORTED_PRIVILEGE);
    }

    /** RFC 3744 section 5: writes the six ACL live properties into an already-open {@code <D:prop>}. */
    private void writeAclProperties(XMLWriter xml) throws IOException {
        // section 5.1/section 5.2: no per-resource ownership/group model exists in
        // this server distinct from filesystem permissions, which
        // aren't principal-addressable via a Realm -- empty is a
        // defined, valid value for "no owner/group known".
        davEmpty(xml, DavConstants.PROP_OWNER);
        davEmpty(xml, DavConstants.PROP_GROUP);

        davStart(xml, DavConstants.PROP_SUPPORTED_PRIVILEGE_SET);
        writeSupportedPrivilegeSet(xml);
        davEnd(xml, DavConstants.PROP_SUPPORTED_PRIVILEGE_SET);

        davStart(xml, DavConstants.PROP_CURRENT_USER_PRIVILEGE_SET);
        writeCurrentUserPrivilegeSet(xml);
        davEnd(xml, DavConstants.PROP_CURRENT_USER_PRIVILEGE_SET);

        davStart(xml, DavConstants.PROP_ACL);
        writeAcl(xml);
        davEnd(xml, DavConstants.PROP_ACL);

        // section 5.8: empty is valid -- this server exposes no principal
        // collection (there's no way to address a Realm's users as
        // WebDAV resources).
        davEmpty(xml, DavConstants.PROP_PRINCIPAL_COLLECTION_SET);
    }

    private void logLinkLeftOut(Path link) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("fine.symlink_left_out"), link));
        }
    }

    /**
     * Builds a request-URI href for a resource. The directory flag must be
     * supplied by the caller (from a plan or pre-fetched attributes) so this
     * never performs a blocking {@code Files.isDirectory} stat.
     */
    private String getHref(Path resource, boolean isDir) {
        Path relative = rootPath.relativize(resource);
        StringBuilder href = new StringBuilder("/");
        for (int i = 0; i < relative.getNameCount(); i++) {
            if (i > 0) {
                href.append("/");
            }
            href.append(encodeURIComponent(relative.getName(i).toString()));
        }
        if (isDir && href.length() > 1) {
            href.append("/");
        }
        return href.toString();
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private String encodeURIComponent(String s) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                result.append(c);
            } else {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) {
                    result.append('%');
                    result.append(HEX[(b >> 4) & 0x0F]);
                    result.append(HEX[b & 0x0F]);
                }
            }
        }
        return result.toString();
    }

    private Path resolveDestination(String dest) {
        try {
            URI uri = new URI(dest);
            String destPath = uri.getPath();
            if (destPath == null) {
                return null;
            }
            return validateAndResolvePath(destPath);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * What a recursive COPY must not re-enter: the directories being copied
     * and the destination they are copied to.
     */
    private static final class CopyGuard {
        private final Path destination;
        private final List<Path> sources = new ArrayList<Path>();

        CopyGuard(Path sourceReal, Path destinationReal) {
            this.destination = destinationReal;
            this.sources.add(sourceReal);
        }
    }

    private void copyDirectory(Path source, Path target, int depth, CopyGuard guard)
            throws IOException {
        if (!Files.exists(target)) {
            Files.createDirectory(target);
        }

        if (depth <= 0) {
            return;
        }

        // An unreadable source directory fails the copy rather than
        // leaving a silently incomplete result.
        for (Path childSource : listChildren(source)) {
            String childName = childSource.getFileName().toString();
            if (isSidecarName(childName)) {
                continue;
            }
            if (Files.isSymbolicLink(childSource)
                    && !isSafeToFollowLink(childSource, guard.sources, guard.destination)) {
                events().warn("warn.copy_skipped_link").attr("child_source", String.valueOf(childSource)).emit();
                continue;
            }
            Path childTarget = target.resolve(childName);

            if (Files.isDirectory(childSource)) {
                guard.sources.add(childSource.toRealPath());
                try {
                    copyDirectory(childSource, childTarget, depth - 1, guard);
                } finally {
                    guard.sources.remove(guard.sources.size() - 1);
                }
            } else {
                Files.copy(childSource, childTarget,
                        StandardCopyOption.REPLACE_EXISTING);
                if (deadPropertyStore != null) {
                    deadPropertyStore.copyProperties(
                            childSource, childTarget);
                }
            }
        }
    }

    /**
     * Decides whether a symbolic link met while walking a collection may be
     * followed. Its target must exist and be inside the web root, so that a
     * link planted in a collection cannot expose outside files, and a
     * directory target must not contain any of {@code ancestors} (the
     * directories being walked) or {@code destination} (where a copy is
     * going), since following it would walk the tree into itself without
     * end.
     *
     * <p>A link that fails these tests is treated as absent: not listed,
     * not reported, not copied. That is what GET already does for a
     * request for such a link.
     *
     * @param link the symbolic link
     * @param ancestors canonical paths of the directories being walked
     * @param destination canonical destination of a copy, or null
     */
    private boolean isSafeToFollowLink(Path link, List<Path> ancestors,
            Path destination) {
        Path real;
        try {
            real = link.toRealPath();
        } catch (IOException e) {
            return false;
        }
        if (!real.startsWith(canonicalRoot)) {
            return false;
        }
        if (Files.isDirectory(real)) {
            if (destination != null && destination.startsWith(real)) {
                return false;
            }
            for (int i = 0; i < ancestors.size(); i++) {
                if (ancestors.get(i).startsWith(real)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns the canonical path of {@code path}, or, if it does not exist
     * yet, that of its nearest existing ancestor with the missing names
     * appended.
     */
    private static Path realPathAllowingMissing(Path path) throws IOException {
        Path existing = path;
        List<Path> missing = new ArrayList<Path>();
        while (existing != null && !Files.exists(existing)) {
            missing.add(existing.getFileName());
            existing = existing.getParent();
        }
        Path result = (existing != null) ? existing.toRealPath() : path;
        for (int i = missing.size() - 1; i >= 0; i--) {
            result = result.resolve(missing.get(i));
        }
        return result;
    }

    /**
     * Lists the entries of a directory. Unlike {@code File.listFiles}, which
     * answers null for any failure, an unreadable directory is reported.
     */
    private static List<Path> listChildren(Path dir) throws IOException {
        List<Path> children = new ArrayList<Path>();
        DirectoryStream<Path> stream = Files.newDirectoryStream(dir);
        try {
            for (Path child : stream) {
                children.add(child);
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        } finally {
            stream.close();
        }
        return children;
    }

    private void deleteDirectory(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            
            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * RFC 4918 section 10.4 - full If header conditional evaluation.
     *
     * <p>Parses the If header using the complete grammar (tagged-list,
     * no-tag-list, Not conditions, state-tokens, and entity-tag
     * conditions) and evaluates it against the resource's current state.
     * Falls back to the Lock-Token header if no If header is present.
     */
    private boolean checkLockToken(Path targetPath) {
        if (lockManager == null) {
            return true;
        }
        
        List<WebDAVLock> locks = lockManager.getCoveringLocks(targetPath);
        if (locks.isEmpty()) {
            return true;
        }
        
        // Evaluate the full If header grammar (RFC 4918 section 10.4)
        if (ifHeader != null) {
            IfHeaderParser parser = new IfHeaderParser(ifHeader);
            List<IfHeaderParser.IfGroup> groups = parser.parse();
            if (!groups.isEmpty()) {
                String currentETag = getResourceETag(targetPath);
                boolean isDir = Files.isDirectory(targetPath);
                String href = getHref(targetPath, isDir);
                return IfHeaderParser.evaluate(groups, targetPath, href,
                        lockManager, currentETag);
            }
        }
        
        // Check Lock-Token header as fallback
        if (lockToken != null) {
            String token = extractLockToken(lockToken);
            if (token != null) {
                return lockManager.validateToken(targetPath, token);
            }
        }
        
        return false;
    }

    /**
     * Returns the current ETag for a resource, or null if unavailable.
     */
    private String getResourceETag(Path resource) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(resource, BasicFileAttributes.class);
            return "\"" + generateETag(resource, attrs) + "\"";
        } catch (IOException e) {
            return null;
        }
    }

    private String extractLockToken(String header) {
        if (header == null) {
            return null;
        }
        // Format: <opaquelocktoken:...>
        int start = header.indexOf('<');
        int end = header.indexOf('>');
        if (start >= 0 && end > start) {
            return header.substring(start + 1, end);
        }
        return header;
    }

    private long parseTimeout(String timeout) {
        if (timeout == null) {
            return DavConstants.DEFAULT_LOCK_TIMEOUT_SECONDS;
        }
        
        if (DavConstants.TIMEOUT_INFINITE.equalsIgnoreCase(timeout)) {
            return -1;
        }
        
        if (timeout.startsWith(DavConstants.TIMEOUT_SECOND_PREFIX)) {
            try {
                long seconds = Long.parseLong(timeout.substring(DavConstants.TIMEOUT_SECOND_PREFIX.length()));
                return Math.min(seconds, DavConstants.MAX_LOCK_TIMEOUT_SECONDS);
            } catch (NumberFormatException e) {
                // ignore
            }
        }
        
        return DavConstants.DEFAULT_LOCK_TIMEOUT_SECONDS;
    }

    private String formatISO8601(long millis) {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.setTimeInMillis(millis);
        return String.format("%04d-%02d-%02dT%02d:%02d:%02dZ",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE),
                cal.get(Calendar.SECOND));
    }

    private String generateETag(Path resource, BasicFileAttributes attrs) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(resource.toString().getBytes(StandardCharsets.UTF_8));
            md.update(String.valueOf(attrs.size()).getBytes(StandardCharsets.UTF_8));
            md.update(String.valueOf(attrs.lastModifiedTime().toMillis()).getBytes(StandardCharsets.UTF_8));
            byte[] digest = md.digest();
            return ByteArrays.toHexString(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(resource.hashCode());
        }
    }

    private void sendError(HttpResponse response, HttpStatus status) {
        response.status(status.code);
        response.longHeader("Content-Length", 0);
        end(response);
    }

    // -------------------------------------------------------------------------
    // Path validation and utilities
    // -------------------------------------------------------------------------

    /**
     * Lexically resolves a request path against {@link #rootPath} with
     * dangerous-component checks only - no {@code Files.*} syscalls.
     * Disk containment / symlink resolve happen later via
     * {@link #bindCanonicalPath()} inside offloaded work.
     */
    private Path resolvePathLexical(String requestPath) {
        if (requestPath == null || requestPath.isEmpty()) {
            return null;
        }

        if (requestPath.contains("\0")) {
            events().warn("warn.rejected_null_byte_path").emit();
            return null;
        }

        if (requestPath.length() > 2048) {
            events().warn("warn.rejected_overly_long_path").emit();
            return null;
        }

        try {
            Path resolvedPath = rootPath;
            // Parse path components separated by /
            int compStart = 0;
            int pathLen = requestPath.length();
            while (compStart <= pathLen) {
                int compEnd = requestPath.indexOf('/', compStart);
                if (compEnd < 0) {
                    compEnd = pathLen;
                }
                String component = requestPath.substring(compStart, compEnd);
                compStart = compEnd + 1;

                if (component.isEmpty()) {
                    continue;
                }

                String decodedComponent;
                try {
                    decodedComponent = URLDecoder.decode(component, "UTF-8");
                } catch (UnsupportedEncodingException e) {
                    return null;
                }

                // Check for double encoding
                String doubleDecoded = decodedComponent;
                try {
                    doubleDecoded = URLDecoder.decode(decodedComponent, "UTF-8");
                } catch (Exception e) {
                    // Ignore
                }
                if (!doubleDecoded.equals(decodedComponent)) {
                    return null;
                }

                if (isDangerousPathComponent(decodedComponent)) {
                    events().warn("warn.rejected_dangerous_path_component")
                            .attr("decoded_component", decodedComponent).emit();
                    return null;
                }

                resolvedPath = resolvedPath.resolve(decodedComponent);
            }

            resolvedPath = resolvedPath.normalize();

            // Lexical containment only (no disk I/O).
            if (!resolvedPath.startsWith(rootPath.normalize())) {
                return null;
            }

            return resolvedPath;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Full path resolve including disk containment - for use only from
     * StorageExecutor work (e.g. Destination header on COPY/MOVE).
     */
    private Path validateAndResolvePath(String requestPath) {
        Path lexical = resolvePathLexical(requestPath);
        if (lexical == null) {
            return null;
        }
        return canonicalizePath(lexical);
    }

    /**
     * Disk containment / symlink resolve for the current request
     * {@link #path}. Call only from offloaded work.
     *
     * @return true if {@link #path} was updated to a safe canonical path
     */
    private boolean bindCanonicalPath() {
        if (path == null) {
            return false;
        }
        Path canonical = canonicalizePath(path);
        if (canonical == null) {
            return false;
        }
        path = canonical;
        return true;
    }

    /**
     * Verifies disk containment (and resolves symlinks for existing paths).
     * Blocking - call only from StorageExecutor work.
     */
    private Path canonicalizePath(Path resolvedPath) {
        if (!isWithinRoot(resolvedPath)) {
            return null;
        }
        if (Files.exists(resolvedPath)) {
            try {
                Path realPath = resolvedPath.toRealPath();
                if (!isWithinRoot(realPath)) {
                    return null;
                }
                return realPath;
            } catch (IOException e) {
                // Allow to proceed with the lexical path
            }
        }
        return resolvedPath;
    }

    private boolean isDangerousPathComponent(String component) {
        if (component == null || component.isEmpty()) {
            return false;
        }
        if ("..".equals(component) || ".".equals(component)) {
            return true;
        }
        if (component.contains("..") || component.contains("./") || component.contains("/.")) {
            return true;
        }
        if (containsDangerousChars(component)) {
            return true;
        }
        for (int i = 0; i < component.length(); i++) {
            if (Character.isISOControl(component.charAt(i))) {
                return true;
            }
        }
        return isReservedWindowsName(component);
    }

    /** Returns true if {@code component} contains any of {@code <>:"|?*}. */
    private static boolean containsDangerousChars(String component) {
        for (int i = 0; i < component.length(); i++) {
            switch (component.charAt(i)) {
            case '<':
            case '>':
            case ':':
            case '"':
            case '|':
            case '?':
            case '*':
                return true;
            default:
                break;
            }
        }
        return false;
    }

    /**
     * Windows reserved device names (case-insensitive), optionally with an
     * extension: CON, PRN, AUX, NUL, COM1-COM9, LPT1-LPT9.
     */
    private static boolean isReservedWindowsName(String component) {
        String upper = component.toUpperCase();
        int dot = upper.indexOf('.');
        String base = (dot < 0) ? upper : upper.substring(0, dot);
        if ("CON".equals(base) || "PRN".equals(base)
                || "AUX".equals(base) || "NUL".equals(base)) {
            return true;
        }
        if (base.length() == 4) {
            char d = base.charAt(3);
            if (d >= '1' && d <= '9') {
                String prefix = base.substring(0, 3);
                return "COM".equals(prefix) || "LPT".equals(prefix);
            }
        }
        return false;
    }

    /**
     * Disk containment check using the cached {@link #canonicalRoot}.
     * Blocking - call only from StorageExecutor work.
     */
    private boolean isWithinRoot(Path path) {
        try {
            if (Files.exists(path)) {
                Path realPath = path.toRealPath();
                return realPath.startsWith(canonicalRoot);
            } else {
                Path normalizedPath = path.normalize();
                Path normalizedRoot = rootPath.normalize();
                Path parent = normalizedPath.getParent();
                while (parent != null && !Files.exists(parent)) {
                    parent = parent.getParent();
                }
                if (parent != null) {
                    Path realParent = parent.toRealPath();
                    if (!realParent.startsWith(canonicalRoot)) {
                        return false;
                    }
                }
                return normalizedPath.startsWith(normalizedRoot);
            }
        } catch (IOException e) {
            return false;
        }
    }

    private Path findIndexFile(Path directory) {
        if (!Files.isDirectory(directory)) {
            return null;
        }
        for (String welcomeFileName : welcomeFiles) {
            if (welcomeFileName != null && !welcomeFileName.isEmpty()) {
                Path welcomeFilePath = directory.resolve(welcomeFileName);
                if (Files.exists(welcomeFilePath) && Files.isReadable(welcomeFilePath) 
                        && !Files.isDirectory(welcomeFilePath)
                        && isWithinRoot(welcomeFilePath)) {
                    return welcomeFilePath;
                }
            }
        }
        return null;
    }

    private String getContentType(Path filePath) {
        if (filePath == null || contentTypes == null) {
            return "application/octet-stream";
        }
        Path fileName = filePath.getFileName();
        if (fileName == null) {
            return "application/octet-stream";
        }
        String name = fileName.toString().toLowerCase();
        int lastDot = name.lastIndexOf('.');
        if (lastDot >= 0 && lastDot < name.length() - 1) {
            String extension = name.substring(lastDot + 1);
            String contentType = contentTypes.get(extension);
            if (contentType != null) {
                return contentType;
            }
        }
        return "application/octet-stream";
    }

    /** How many directory entries are formatted before they are sent. */
    private static final int LISTING_BATCH_SIZE = 64;

    /**
     * A directory listing, generated a batch of entries at a time off the
     * loop. The next batch is not formatted until this one has been taken.
     */
    private final class ListingStream {

        private final HttpResponse response;
        private final Path directory;
        private final String relativePath;
        private List<Path> entries;
        private int index;
        private boolean done;

        ListingStream(HttpResponse response, Path directory, String requestPath) {
            this.response = response;
            this.directory = directory;
            String displayPath = requestPath;
            if (displayPath == null || displayPath.isEmpty()) {
                displayPath = "/";
            }
            if (!displayPath.endsWith("/")) {
                displayPath += "/";
            }
            this.relativePath = displayPath;
        }

        void next() {
            offload(response, new Callable<byte[]>() {
                @Override
                public byte[] call() {
                    return nextBatch();
                }
            }, new StorageExecutor.Callback<byte[]>() {
                @Override
                public void completed(byte[] batch) {
                    send(ByteBuffer.wrap(batch));
                }

                @Override
                public void failed(Throwable error) {
                    events().error("severe.error_processing_get_head").thrown(error).emit();
                    response.cancel();
                }
            });
        }

        private void send(ByteBuffer batch) {
            writeThen(response, batch, new Runnable() {
                @Override
                public void run() {
                    if (done) {
                        response.endMessage();
                        return;
                    }
                    response.onWritable(new Runnable() {
                        @Override
                        public void run() {
                            ListingStream.this.next();
                        }
                    });
                }
            });
        }

        private byte[] nextBatch() {
            StringBuilder html = new StringBuilder();
            if (entries == null) {
                appendHeading(html);
                try {
                    entries = listChildren(directory);
                    Collections.sort(entries, new DirectoryListingComparator());
                } catch (Exception e) {
                    entries = new ArrayList<Path>();
                    html.append("<li><em>Error reading directory contents</em></li>\n");
                }
            }
            int end = Math.min(entries.size(), index + LISTING_BATCH_SIZE);
            while (index < end) {
                appendEntry(html, entries.get(index++));
            }
            if (index == entries.size()) {
                done = true;
                html.append("</ul>\n<hr>\n");
                html.append("<address>gumdrop Server</address>\n");
                html.append("</body></html>\n");
            }
            return html.toString().getBytes(StandardCharsets.UTF_8);
        }

        private void appendHeading(StringBuilder html) {
            html.append("<!DOCTYPE html>\n");
            html.append("<html><head><title>Directory listing for ").append(escapeHtml(relativePath)).append("</title></head>\n");
            html.append("<body>\n");
            html.append("<h1>Directory listing for ").append(escapeHtml(relativePath)).append("</h1>\n");
            html.append("<hr>\n<ul>\n");
        
            if (!relativePath.equals("/")) {
                String parentPath = relativePath.substring(0, relativePath.lastIndexOf('/', relativePath.length() - 2) + 1);
                html.append("<li><a href=\"").append(escapeHtml(parentPath)).append("\">../</a></li>\n");
            }
        }

        private void appendEntry(StringBuilder html, Path file) {
            try {
                String filename = file.getFileName().toString();
                if (isSidecarName(filename)) {
                    return;
                }
                if (Files.isSymbolicLink(file)
                        && !isSafeToFollowLink(file, new ArrayList<Path>(), null)) {
                    logLinkLeftOut(file);
                    return;
                }
                boolean isDirectory = Files.isDirectory(file);
                String displayName = isDirectory
                        ? filename + "/" : filename;

                html.append("<li><a href=\"");
                html.append(escapeHtml(relativePath));
                html.append(escapeHtml(filename));
                html.append(isDirectory ? "/" : "");
                html.append("\">");
                html.append(escapeHtml(displayName));
                html.append("</a>");

                if (!isDirectory) {
                    html.append(" (").append(formatFileSize(Files.size(file))).append(")");
                }

                html.append("</li>\n");
            } catch (Exception e) {
                // Skip
            }
        }
    }

    private String escapeHtml(String text) {
        return text.replace("&", "&amp;")
                  .replace("<", "&lt;")
                  .replace(">", "&gt;")
                  .replace("\"", "&quot;")
                  .replace("'", "&#x27;");
    }

    private String formatFileSize(long bytes) {
        return QuotaPolicy.formatSize(bytes);
    }

    private static class DirectoryListingComparator implements Comparator<Path> {
        @Override
        public int compare(Path f1, Path f2) {
            boolean f1IsDir = Files.isDirectory(f1);
            boolean f2IsDir = Files.isDirectory(f2);
            if (f1IsDir != f2IsDir) {
                return f1IsDir ? -1 : 1;
            }
            return f1.getFileName().toString().compareToIgnoreCase(
                    f2.getFileName().toString());
        }
    }
}
