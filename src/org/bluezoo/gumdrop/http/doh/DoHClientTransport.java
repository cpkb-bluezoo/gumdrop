/*
 * DoHClientTransport.java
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

package org.bluezoo.gumdrop.http.doh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bluezoo.gumdrop.ScheduledTimer;
import org.bluezoo.gumdrop.dns.client.DnsClientTransport;
import org.bluezoo.gumdrop.dns.client.DnsClientTransportHandler;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.client.HttpResponseHandler;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.tls.TlsConfig;
import javax.net.ssl.X509TrustManager;

/**
 * DNS-over-HTTPS (DoH) transport for DNS client queries.
 * RFC 8484: DNS Queries over HTTPS (DoH).
 *
 * <p>RFC 8484 section 4.1: queries are sent as HTTP POST requests with
 * content type {@code application/dns-message}. The request body is the
 * raw DNS wire-format query. The response body is the raw DNS
 * wire-format response.
 *
 * <p>RFC 8484 section 4.1: the Accept header MUST include
 * {@code application/dns-message}.
 *
 * <p>RFC 8484 section 4.1: the URI template path defaults to
 * {@code /dns-query} but is configurable.
 *
 * <p>RFC 8484 section 5.1: the default port is 443 (standard HTTPS).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DnsClientTransport
 * @see <a href="https://www.rfc-editor.org/rfc/rfc8484">RFC 8484</a>
 */
public class DoHClientTransport implements DnsClientTransport {

    // RFC 8484 section 6
    static final String DNS_MESSAGE_CONTENT_TYPE = "application/dns-message";

    // RFC 8484 section 5.1
    private static final int DEFAULT_DOH_PORT = 443;

    // RFC 8484 section 4.1: default URI template path
    private static final String DEFAULT_PATH = "/dns-query";

    private static final ScheduledTimer TIMER =
            new ScheduledTimer("gumdrop-doh-transport");

    static {
        TIMER.start();
    }

    private HttpClient httpClient;
    private DnsClientTransportHandler handler;
    private volatile boolean connected;
    /** Released once the connection is up or has failed; see {@link #awaitConnected}. */
    private final CountDownLatch connectedLatch = new CountDownLatch(1);

    /** Queries sent before the connection was up. Guarded by itself. */
    private final List<byte[]> waiting = new ArrayList<byte[]>();
    /** True from {@link #open} until the connection is up or has failed. */
    private boolean connecting;
    private volatile boolean closed;

    private String path = DEFAULT_PATH;
    private TlsConfig tls;

    /**
     * Sets the URI path for DoH queries.
     * RFC 8484 section 4.1: the path component of the URI template.
     *
     * @param path the path (default {@code /dns-query})
     */
    public DoHClientTransport path(String path) {
        this.path = path;
        return this;
    }

    /**
     * Returns the URI path used for DoH queries.
     *
     * @return the path
     */
    public String getPath() {
        return path;
    }

    /**
     * Sets the TLS settings for the underlying HTTPS connection: trust
     * material, and this client's own identity to present if the server
     * requests client certificate authentication (mTLS). Must be called
     * before {@link #open}.
     *
     * @param tls the TLS configuration, or null for the defaults
     */
    public DoHClientTransport tls(TlsConfig tls) {
        this.tls = tls;
        return this;
    }

    @Override
    public void open(InetAddress server, int port, SelectorLoop loop,
                     DnsClientTransportHandler handler) throws IOException {
        if (loop == null || loop.getGumdrop() == null) {
            throw new IOException(
                    "DoHClientTransport requires a SelectorLoop owned by a running Gumdrop");
        }
        this.handler = handler;
        if (port <= 0) {
            port = DEFAULT_DOH_PORT;
        }
        // by address, not string, so that a name carried with it is kept
        httpClient = newHttpClient(loop, server, port);
        httpClient.secure(true);
        if (tls != null) {
            httpClient.tls(tls);
        }
        synchronized (waiting) {
            connecting = true;
        }
        httpClient.connect(loop.getGumdrop(), new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
                List<byte[]> queries;
                synchronized (waiting) {
                    if (!connecting) {
                        return;
                    }
                    connecting = false;
                    connected = true;
                    queries = new ArrayList<byte[]>(waiting);
                    waiting.clear();
                }
                for (int i = 0; i < queries.size(); i++) {
                    post(queries.get(i));
                }
                connectedLatch.countDown();
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                // TLS details not needed for DoH transport
            }

            @Override
            public void onError(Exception cause) {
                abandonConnecting();
                DoHClientTransport.this.handler.onError(cause);
                connectedLatch.countDown();
            }

            @Override
            public void onDisconnected() {
                abandonConnecting();
                connected = false;
                closed = true;
            }
        });
    }

    /**
     * Creates the underlying HTTP client. Package-private seam so tests can
     * substitute a client that needs no network.
     */
    HttpClient newHttpClient(SelectorLoop loop, InetAddress host, int port) {
        return new HttpClient(loop, host, port);
    }

    /**
     * Blocks until the underlying HTTPS connection is established or has
     * failed. Synchronisation point for tests; the timeout only converts a
     * hang into a failure.
     *
     * @param timeoutMs hang-guard timeout in milliseconds
     * @return false only if the timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     */
    boolean awaitConnected(long timeoutMs) throws InterruptedException {
        return connectedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    // RFC 8484 section 4.1: send DNS query as HTTP POST with
    // Content-Type: application/dns-message
    @Override
    public void send(ByteBuffer data) {
        synchronized (waiting) {
            if (connecting) {
                // open() has returned but the connection is not up yet: a
                // resolver's first query arrives here
                byte[] copy = new byte[data.remaining()];
                data.get(copy);
                waiting.add(copy);
                return;
            }
        }
        if (!connected) {
            handler.onError(new IOException("DoH connection is not open"));
            return;
        }
        byte[] queryBytes = new byte[data.remaining()];
        data.get(queryBytes);
        post(queryBytes);
    }

    private void abandonConnecting() {
        synchronized (waiting) {
            connecting = false;
            waiting.clear();
        }
    }

    private void post(byte[] queryBytes) {
        DoHResponseHandler responseHandler =
                new DoHResponseHandler(handler);
        final HttpRequest request = httpClient.post(path, responseHandler);
        // RFC 8484 section 4.1
        request.header("Content-Type", DNS_MESSAGE_CONTENT_TYPE);
        request.header("Accept", DNS_MESSAGE_CONTENT_TYPE);

        final ByteBuffer body = ByteBuffer.wrap(queryBytes);
        new Runnable() {
            @Override
            public void run() {
                request.bodyContent(body);
                if (body.hasRemaining()) {
                    request.onWritable(this);
                } else {
                    request.endMessage();
                }
            }
        }.run();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return TIMER.schedule(null, delayMs, callback);
    }

    @Override
    public void close() {
        abandonConnecting();
        if (httpClient != null) {
            httpClient.close();
        }
    }

    /**
     * Accumulates the HTTP response body (the DNS wire-format response)
     * and delivers it to the transport handler on completion.
     */
    private static class DoHResponseHandler implements HttpResponseHandler {

        private final DnsClientTransportHandler handler;
        private final ByteArrayOutputStream accumulator =
                new ByteArrayOutputStream(512);
        private boolean success;

        DoHResponseHandler(DnsClientTransportHandler handler) {
            this.handler = handler;
        }

        // RFC 8484 section 4.2.1: a successful response uses HTTP 200
        @Override
        public void status(int code) {
            HttpStatus status = HttpStatus.fromCode(code);
            if (status.isSuccess()) {
                success = true;
            } else {
                handler.onError(new IOException(
                        "DoH server returned HTTP error: " + status));
            }
        }

        // RFC 8484 section 4.2.1: could validate the content type here

        @Override
        public void bodyContent(ByteBuffer data) {
            if (!success) {
                return;
            }
            byte[] buf = new byte[data.remaining()];
            data.get(buf);
            accumulator.write(buf, 0, buf.length);
        }

        @Override
        public void endMessage() {
            if (success && accumulator.size() > 0) {
                handler.onReceive(
                        ByteBuffer.wrap(accumulator.toByteArray()));
            }
        }

        @Override
        public void failed(Exception ex) {
            handler.onError(ex);
        }
    }
}
