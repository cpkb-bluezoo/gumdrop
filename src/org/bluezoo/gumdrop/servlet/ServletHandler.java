/*
 * ServletHandler.java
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

package org.bluezoo.gumdrop.servlet;

import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.http.server.DefaultHttpRequestHandler;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.HttpUtils;
import org.bluezoo.gumdrop.mime.ContentDisposition;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * HTTP request handler for the servlet container.
 *
 * <p>This handler bridges the async, event-driven HTTP layer with the
 * blocking servlet API. Request body data is delivered via a {@link
 * RequestBodyStream} that the servlet reads from (applying backpressure -
 * {@code pauseRequestBody()}/{@code resumeRequestBody()} - rather than
 * blocking the SelectorLoop thread when the servlet reads slower than the
 * network delivers), and response body data is streamed to {@link
 * HttpResponse} as the servlet writes it, rather than buffered in
 * full (issue #120).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class ServletHandler extends DefaultHttpRequestHandler {

    private EventLogger events() {
        return getTelemetryConfig().getLogger(ServletHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.servlet.L10N");

    private final Container container;
    private final int bufferSize;

    // The HTTP response state - provides connection info and response sending
    private final HttpResponse state;

    /**
     * Returns the telemetry configuration this request's events go to: its
     * loop's, else its container's. Never null.
     */
    TelemetryConfig getTelemetryConfig() {
        SelectorLoop loop = state.getSelectorLoop();
        return loop != null ? loop.getTelemetryConfig() : container.getTelemetryConfig();
    }

    // Non-blocking bridge for delivering request body to the servlet
    private RequestBodyStream bodyStream;

    // Servlet request/response
    private Request request;
    private Response response;

    // Request state
    private AtomicBoolean requestFinished = new AtomicBoolean(false);
    private Map<String, String> requestTrailerFields;

    // Response state
    private int statusCode;
    private ServletHeaders responseHeaders;
    private long contentLength;
    private boolean responseComplete;
    private Supplier<Map<String, String>> trailerFieldsSupplier;

    // Streaming dispatch state: headers/body-start are each sent to the
    // network at most once, lazily, on first use (see ensureHeadersSent()/
    // ensureBodyStarted()) rather than deferred to endResponse().
    private boolean headersSent;
    private boolean bodyStarted;
    private volatile boolean writePossibleScheduled;

    // The request, assembled from the message events until its header
    // section ends
    private HttpMethod requestMethod;
    private String requestProtocol;
    private boolean headersEnded;
    private String requestTarget;
    private ServletHeaders requestHeaders = new ServletHeaders();

    public ServletHandler(Container container, HttpResponse response, int bufferSize) {
        this.container = container;
        this.state = response;
        this.bufferSize = bufferSize;
    }

    Container getContainer() {
        return container;
    }

    /**
     * Publishes servlet identity for HTTP access logging without altering
     * protocol-layer {@link org.bluezoo.gumdrop.http.server.HttpResponse#getPrincipal()}.
     */
    void publishApplicationPrincipal(Request request) {
        if (request != null) {
            state.setApplicationPrincipal(request.getUserPrincipal());
        }
    }

    // -------------------------------------------------------------------------
    // HttpRequestHandler implementation
    // -------------------------------------------------------------------------

    private static String text(ByteBuffer b) {
        byte[] octets = new byte[b.remaining()];
        b.duplicate().get(octets);
        return new String(octets, StandardCharsets.ISO_8859_1);
    }

    @Override
    public void method(HttpMethod method) {
        requestMethod = method;
    }

    @Override
    public void protocol(ByteBuffer protocol) {
        requestProtocol = text(protocol);
    }

    @Override
    public void target(ByteBuffer target) {
        requestTarget = text(target);
    }

    @Override
    public void authority(ByteBuffer authority) {
        requestHeaders.add(new Header("host", text(authority)));
    }

    @Override
    public void contentType(ContentType contentType) {
        requestHeaders.add(new Header("content-type", contentType.toHeaderValue()));
    }

    @Override
    public void contentDisposition(ContentDisposition contentDisposition) {
        requestHeaders.add(new Header("content-disposition", contentDisposition.toHeaderValue()));
    }

    @Override
    public void longHeader(String name, long value) {
        requestHeaders.add(new Header(name, Long.toString(value)));
    }

    @Override
    public void dateHeader(String name, java.time.Instant value) {
        requestHeaders.add(new Header(name, new org.bluezoo.gumdrop.http.HttpDateFormat().format(value.toEpochMilli())));
    }

    @Override
    public void header(String name, ByteBuffer value) {
        if (headersEnded) {
            // a trailer field, after the body
            if (requestTrailerFields == null) {
                requestTrailerFields = new LinkedHashMap<String, String>();
            }
            requestTrailerFields.put(name.toLowerCase(), text(value));
            return;
        }
        requestHeaders.add(new Header(name, text(value)));
    }

    @Override
    public void endHeaders() {
        headersEnded = true;
        String method = requestMethod == null ? null : requestMethod.name();
        ServletHeaders requestHeaders = this.requestHeaders;
        try {
            // Non-blocking bridge for request body delivery. write() (via
            // offer()) never blocks the SelectorLoop thread; it applies
            // backpressure through pauseRequestBody()/resumeRequestBody()
            // instead.
            bodyStream = new RequestBodyStream();
            bodyStream.setResumeCallback(new Runnable() {
                @Override
                public void run() {
                    // May be called from the worker thread (inside
                    // RequestBodyStream.read()); resumeRequestBody() must
                    // run on the SelectorLoop thread.
                    ServletHandler.this.state.execute(new Runnable() {
                        @Override
                        public void run() {
                            ServletHandler.this.state.resumeRequestBody();
                        }
                    });
                }
            });

            // Create Request and Response
            request = new Request(this, bufferSize, method, requestTarget, requestHeaders, bodyStream);
            request.protocol = requestProtocol;
            response = new Response(this, request, bufferSize);

            // Dispatch to worker thread for servlet execution
            container.serviceRequest(this);

        } catch (IOException e) {
            events().error("error.create_pipe").thrown(e).emit();
            sendError(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    public void bodyContent(ByteBuffer data) {
        if (bodyStream == null) {
            return;
        }

        byte[] buf = new byte[data.remaining()];
        data.get(buf);
        // Already running on the SelectorLoop thread here, so
        // pauseRequestBody() can be called directly.
        boolean shouldPause = bodyStream.offer(buf);
        if (shouldPause) {
            state.pauseRequestBody();
        }

        if (request != null) {
            request.in.dispatchDataAvailable();
        }
    }

    @Override
    public void endMessage() {
        requestFinished.set(true);
        // Signal EOF to the servlet's InputStream
        if (bodyStream != null) {
            bodyStream.finish();
        }

        if (request != null) {
            request.in.dispatchDataAvailable();
        }
    }

    // -------------------------------------------------------------------------
    // Accessors for Request/Response
    // -------------------------------------------------------------------------

    /**
     * Returns the HttpResponse for this request.
     * This provides connection info, TLS info, and response sending.
     */
    HttpResponse getState() {
        return state;
    }

    Request getRequest() {
        return request;
    }

    Response getResponse() {
        return response;
    }

    /**
     * Returns request trailer fields, or empty map if none.
     */
    Map<String, String> getRequestTrailerFields() {
        return requestTrailerFields != null ? requestTrailerFields : Collections.emptyMap();
    }

    /**
     * Returns true if request body has finished.
     */
    boolean isRequestFinished() {
        return requestFinished.get();
    }

    /**
     * Runs a ReadListener/WriteListener callback on the connection's I/O
     * thread when available.
     */
    void dispatchContainerCallback(Runnable task) {
        if (state != null) {
            state.execute(task);
        } else {
            task.run();
        }
    }

    /**
     * Dispatches a task to the servlet worker pool. Called from the
     * connection's I/O thread.
     */
    void dispatchWorkerTask(Runnable task, Runnable onRejected) {
        container.executeWorker(task, onRejected);
    }

    boolean isResponseWritable() {
        if (state == null) {
            return true;
        }
        // Unsent body data is either still queued for the connection's
        // I/O thread or already held by the transport: count both, or a
        // worker that outruns the I/O thread is never held back.
        long unsent = queuedResponseBytes.get();
        unsent += (long) state.pendingResponseBytes();
        return unsent <= (long) PENDING_RESPONSE_HIGH_WATERMARK;
    }

    // -------------------------------------------------------------------------
    // Response operations (called by Response on worker thread)
    // -------------------------------------------------------------------------

    boolean isResponseStarted() {
        return response != null && response.committed;
    }

    void commit(int statusCode, ServletHeaders headers) {
        this.statusCode = statusCode;
        this.responseHeaders = headers;

        // Update hit statistics
        if (request.context != null) {
            request.context.hitStatistics.addHit(statusCode);
        }
    }

    // Above this many buffered-but-unsent bytes for the stream, writeBody()
    // blocks the calling (worker) thread until the transport drains below
    // it, rather than letting the transport's pending-data queue grow
    // without bound while a slow/unresponsive peer never opens its
    // flow-control window (issue #123). It has to stay well below the
    // transport's outbound buffer ceiling (TransportFactory
    // maxNetOutSize, 4MB by default): a connection whose outbound buffer
    // passes that ceiling is closed, which truncates the response.
    private static final int PENDING_RESPONSE_HIGH_WATERMARK = 1024 * 1024;

    // A blocking write larger than this is handed to the transport in
    // pieces, waiting for the transport between them as needed, so that
    // one large write cannot overrun the outbound buffer on its own.
    private static final int MAX_BODY_PIECE = 64 * 1024;

    // Body bytes queued by writeBody() for the connection's I/O thread
    // that it has not passed to the transport yet.
    private final AtomicLong queuedResponseBytes = new AtomicLong();

    void writeBody(ByteBuffer buf) {
        writeBody(buf, false);
    }

    /**
     * Queues a response body chunk for sending on the connection's I/O thread.
     *
     * @param buf body bytes to send
     * @param transferOwnership if true, {@code buf} is handed off to the
     *     transport and must not be reused by the caller; if false, a copy
     *     is made because the caller may still mutate or reuse the buffer
     */
    void writeBody(ByteBuffer buf, boolean transferOwnership) {
        final int length = buf.remaining();
        final ByteBuffer payload;
        if (transferOwnership) {
            payload = buf;
        } else {
            payload = ByteBuffer.allocate(length);
            payload.put(buf);
            payload.flip();
        }
        contentLength += (long) length;

        ensureBodyStarted();
        if (response != null && response.isNonBlockingWrite()) {
            // the application's write has already been checked for
            // readiness, and what one write hands over is taken whole
            queueBody(payload);
            if (!isResponseWritable()) {
                scheduleWritePossibleNotification();
            }
            return;
        }
        while (payload.remaining() > MAX_BODY_PIECE) {
            int end = payload.position() + MAX_BODY_PIECE;
            ByteBuffer piece = payload.duplicate();
            piece.limit(end);
            payload.position(end);
            if (!isResponseWritable()) {
                awaitWritable();
            }
            queueBody(piece);
        }
        if (!isResponseWritable()) {
            awaitWritable();
        }
        queueBody(payload);
    }

    /**
     * Queues body data for the connection's I/O thread to pass to the
     * transport.
     */
    @Override
    public void failed(Exception cause) {
        // nothing more will be taken: let what waits for that go on
        ByteBuffer dropped = unsent.poll();
        while (dropped != null) {
            queuedResponseBytes.addAndGet(-(long) dropped.remaining());
            dropped = unsent.poll();
        }
        sendUnsent();
    }

    // Chunks the transport has had no room for, in order. The servlet is
    // held back once too much is outstanding (see isResponseWritable), so
    // this stays bounded. Used on the I/O thread only.
    private final Queue<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
    private boolean awaitingRoom;
    private Runnable whenSent;

    private final Runnable resumeSending = new Runnable() {
        @Override
        public void run() {
            awaitingRoom = false;
            sendUnsent();
        }
    };

    private void sendUnsent() {
        ByteBuffer next = unsent.peek();
        while (next != null) {
            int before = next.remaining();
            state.bodyContent(next);
            queuedResponseBytes.addAndGet((long) (next.remaining() - before));
            if (next.hasRemaining()) {
                awaitingRoom = true;
                state.onWritable(resumeSending);
                return;
            }
            unsent.remove();
            next = unsent.peek();
        }
        if (whenSent != null) {
            Runnable task = whenSent;
            whenSent = null;
            task.run();
        }
    }

    // runs a task once every chunk has been taken: now, if they have been
    private void whenAllSent(Runnable task) {
        if (unsent.isEmpty()) {
            task.run();
        } else {
            whenSent = task;
        }
    }

    private void queueBody(final ByteBuffer chunk) {
        // Fire-and-forget: state.execute() preserves submission order (it
        // is backed by the connection's SelectorLoop task queue), so this
        // chunk is guaranteed to be sent before any later writeBody() call
        // or the final endResponse() completion, without the worker
        // thread needing to wait for each individual chunk in the normal
        // case.
        final long length = (long) chunk.remaining();
        queuedResponseBytes.addAndGet(length);
        state.execute(new Runnable() {
            @Override
            public void run() {
                unsent.add(chunk);
                if (!awaitingRoom) {
                    sendUnsent();
                }
            }
        });
    }

    private void scheduleWritePossibleNotification() {
        if (writePossibleScheduled || state == null
                || response == null || !response.isNonBlockingWrite()) {
            return;
        }
        writePossibleScheduled = true;
        final Runnable notification = new Runnable() {
            @Override
            public void run() {
                writePossibleScheduled = false;
                if (response != null && response.isNonBlockingWrite()) {
                    response.notifyWritePossible();
                    if (!isResponseWritable()) {
                        scheduleWritePossibleNotification();
                    }
                }
            }
        };
        state.execute(new Runnable() {
            @Override
            public void run() {
                registerWritable(notification);
            }
        });
    }

    // How long writeBody() will block waiting for the transport to drain
    // before giving up on a stalled/dead peer and cancelling the stream.
    private static final long PENDING_RESPONSE_WAIT_TIMEOUT_MS = 30000L;

    /**
     * Blocks the calling (worker) thread until the transport signals it
     * can accept more response body data, or {@link
     * #PENDING_RESPONSE_WAIT_TIMEOUT_MS} elapses. Marshalled through
     * {@code state.execute()} since {@code onWritable()} must be called
     * on the connection's SelectorLoop thread.
     *
     * <p>A timeout means the peer has stopped acknowledging data for
     * that long (e.g. a dead connection that hasn't been detected yet) -
     * the stream is cancelled rather than leaving the worker thread
     * blocked indefinitely.
     */
    private void awaitWritable() {
        final CountDownLatch latch = new CountDownLatch(1);
        final Runnable release = new Runnable() {
            @Override
            public void run() {
                latch.countDown();
            }
        };
        state.execute(new Runnable() {
            @Override
            public void run() {
                registerWritable(release);
            }
        });
        try {
            if (!latch.await(PENDING_RESPONSE_WAIT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                events().warn("warn.backpressure_timeout").emit();
                state.execute(new Runnable() {
                    @Override
                    public void run() {
                        state.onWritable(null);
                        state.cancel();
                    }
                });
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs {@code callback} once the transport has sent what it holds.
     * Runs on the connection's I/O thread, after every body chunk queued
     * before it, so the transport holds all the unsent data there is. If
     * that is none there is no write left to complete, and so nothing
     * that would ever notify: the callback then runs at once.
     */
    private void registerWritable(final Runnable callback) {
        if (!unsent.isEmpty()) {
            whenAllSent(new Runnable() {
                @Override
                public void run() {
                    registerWritable(callback);
                }
            });
            return;
        }
        if (state.pendingResponseBytes() == 0) {
            callback.run();
        } else {
            state.onWritable(callback);
        }
    }

    /** Sends response headers to the network, at most once, lazily. */
    private synchronized void ensureHeadersSent() {
        if (headersSent) {
            return;
        }
        headersSent = true;
        final int status = statusCode;
        final ServletHeaders fields = responseHeaders;
        state.execute(new Runnable() {
            @Override
            public void run() {
                // the code the servlet set, whether or not it has a
                // name here (Response keeps it within 100 to 599)
                state.status(status);
                if (fields != null) {
                    for (Header header : fields) {
                        state.header(header.getName(), header.getValue());
                    }
                }
            }
        });
    }

    /**
     * Sends response headers (if not already sent) and records that the
     * response body has started, at most once, lazily on the first {@link
     * #writeBody(ByteBuffer)} call. The first body content ends the header
     * section.
     */
    private synchronized void ensureBodyStarted() {
        ensureHeadersSent();
        if (bodyStarted) {
            return;
        }
        bodyStarted = true;
    }

    void endResponse() {
        endResponse(null);
    }

    /**
     * Finishes the response, invoking {@code onComplete} (if non-null)
     * once the network send has actually finished, rather than blocking
     * the calling (worker pool) thread until then.
     *
     * @param onComplete callback run after the response has been sent, or
     *      null; may run on the connection's SelectorLoop thread
     */
    void endResponse(Runnable onComplete) {
        responseComplete = true;
        // Covers the empty-body case (headers were never sent because
        // writeBody() was never called).
        ensureHeadersSent();
        sendResponse(onComplete);
    }

    Supplier<Map<String, String>> getTrailerFieldsSupplier() {
        return trailerFieldsSupplier;
    }

    void setTrailerFieldsSupplier(Supplier<Map<String, String>> supplier) {
        this.trailerFieldsSupplier = supplier;
    }

    // -------------------------------------------------------------------------
    // Server push support
    // -------------------------------------------------------------------------

    boolean supportsServerPush() {
        return true; // Let pushPromise determine actual support
    }

    /**
     * Sends a server push for the servlet. Called on a worker thread, so
     * the PUSH_PROMISE (HPACK state, the connection's writes) is
     * rescheduled onto the connection's own selector loop; the push is
     * fire-and-forget, as the Servlet API defines no result.
     */
    void executePush(String method, String uri, List<String[]> pushHeaders) {
        final HttpMethod pushMethod = HttpMethod.of(method);
        final String target = uri;
        final List<String[]> fields = pushHeaders;
        state.execute(new Runnable() {
            @Override
            public void run() {
                state.startPushPromise(pushMethod, target);
                for (String[] field : fields) {
                    state.header(field[0], field[1]);
                }
                state.endPushPromise();
            }
        });
    }

    /**
     * Sheds this request with a 503 Service Unavailable response.
     *
     * <p>Called by {@link Container#serviceRequest} on the SelectorLoop
     * thread when the worker pool and its bounded queue are both saturated,
     * providing backpressure instead of unbounded queueing.
     */
    public void serviceUnavailable() {
        sendError(HttpStatus.SERVICE_UNAVAILABLE);
    }

    // -------------------------------------------------------------------------
    // Private methods
    // -------------------------------------------------------------------------

    private void sendError(HttpStatus status) {
        state.status(status.code);
        state.longHeader("Content-Length", 0L);
        state.endMessage();
    }

    /**
     * Sends the buffered response via {@link HttpResponse}.
     *
     * <p>If the response state is owned by a SelectorLoop and we are not
     * on that thread, the actual send is marshalled onto the SelectorLoop
     * via {@link SelectorLoop#invokeLater(Runnable)} so that transport
     * implementations (e.g. HTTP/3 / QUIC) that are not thread-safe are
     * only ever called from their owning I/O thread.
     *
     * <p>Fire-and-forget: the calling (worker pool) thread is not blocked
     * waiting for the send to finish, including any TLS/socket work that
     * entails - worker threads are the scarce, bounded resource, and
     * parking one per in-flight response for the duration of a network
     * write (which depends on the client's download speed) halves usable
     * pool capacity under load. {@code onComplete}, if non-null, runs once
     * the send has actually finished, standing in for whatever
     * worker-thread-owned cleanup used to run immediately after the old
     * blocking call.
     *
     * @param onComplete callback run after the response has been sent, or
     *      null; may run on the connection's SelectorLoop thread, never on
     *      the calling thread
     */
    private void sendResponse(final Runnable onComplete) {
        SelectorLoop loop = state.getSelectorLoop();
        if (loop == null) {
            finishResponse(onComplete);
            return;
        }
        loop.invokeLater(new Runnable() {
            public void run() {
                finishResponse(onComplete);
            }
        });
    }

    // on the I/O thread: once all of the body has been taken
    private void finishResponse(final Runnable onComplete) {
        Runnable finish = new Runnable() {
            @Override
            public void run() {
                try {
                    sendResponseDirect();
                } finally {
                    if (onComplete != null) {
                        onComplete.run();
                    }
                }
            }
        };
        whenAllSent(finish);
    }

    /**
     * Finishes the response. Headers and any body content have already
     * been streamed to the network as the servlet produced them (see
     * {@link #ensureHeadersSent()}, {@link #ensureBodyStarted()}, {@link
     * #writeBody(ByteBuffer)}) - this only needs to close out the body
     * (if one was started), send trailers, and complete the response.
     */
    private void sendResponseDirect() {
        try {
            if (bodyStarted) {
                Map<String, String> trailerFields = null;
                if (trailerFieldsSupplier != null) {
                    try {
                        trailerFields = trailerFieldsSupplier.get();
                    } catch (Exception e) {
                        events().warn("warn.trailer_fields_error")
                                .attr("reason", e.getMessage()).emit();
                    }
                }
                if (trailerFields != null && !trailerFields.isEmpty()) {
                    for (Map.Entry<String, String> entry : trailerFields.entrySet()) {
                        // a field that must be known before the content
                        // cannot be a trailer; a recipient may ignore it
                        // (RFC 9110 section 6.5.1)
                        if (!HttpUtils.isForbiddenInTrailers(entry.getKey())) {
                            state.header(entry.getKey(), entry.getValue());
                        }
                    }
                }
            }

            state.endMessage();

        } catch (Exception e) {
            events().error("severe.error_sending_response").thrown(e).emit();
            state.cancel();
        }
    }

}
