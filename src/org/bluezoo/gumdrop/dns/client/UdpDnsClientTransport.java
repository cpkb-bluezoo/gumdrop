/*
 * UdpDnsClientTransport.java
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

package org.bluezoo.gumdrop.dns.client;

import org.bluezoo.gumdrop.Gumdrop;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.UdpEndpoint;
import org.bluezoo.gumdrop.UdpTransportFactory;

/**
 * Plain UDP transport for DNS client queries.
 * RFC 1035 section 4.2.1: DNS queries over UDP use port 53. Each query
 * and response is carried as a single UDP datagram. Messages are limited
 * to 512 octets unless EDNS0 (RFC 6891) negotiates a larger size.
 * If the response is truncated (TC bit), the client should retry over TCP
 * (RFC 1035 section 4.2.2).
 *
 * <p>Wraps {@link UdpTransportFactory} to send and receive DNS messages
 * as single UDP datagrams on port 53 (or a configured port).
 *
 * <p>This is the default transport used by {@link DnsResolver}.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DnsClientTransport
 */
public class UdpDnsClientTransport implements DnsClientTransport {

    // longer than any query is waited for
    private static final long SOCKET_LIFETIME_MS = 30000;

    // timers, and finding out at open time that the server can be reached
    private UdpEndpoint endpoint;
    private Gumdrop gumdrop;
    private SelectorLoop loop;
    private InetAddress server;
    private int port;
    private DnsClientTransportHandler handler;
    private final Map<Integer, UdpEndpoint> queries =
            new ConcurrentHashMap<Integer, UdpEndpoint>();

    @Override
    public void open(InetAddress server, int port, SelectorLoop loop,
                     DnsClientTransportHandler handler) throws IOException {
        if (loop == null || loop.getGumdrop() == null) {
            throw new IOException(
                    "UdpDnsClientTransport requires a SelectorLoop owned by a running Gumdrop");
        }
        this.gumdrop = loop.getGumdrop();
        this.loop = loop;
        this.server = server;
        this.port = port;
        this.handler = handler;
        this.endpoint = connect(new UdpProtocolHandler(handler));
    }

    private UdpEndpoint connect(ProtocolHandler protocolHandler) throws IOException {
        UdpTransportFactory factory = new UdpTransportFactory();
        factory.start();
        return factory.connect(gumdrop, server, port, protocolHandler, loop);
    }

    /**
     * {@inheritDoc}
     *
     * <p>RFC 5452 section 9.2: each query is sent from a socket of its own, so
     * that forging a reply means guessing the source port as well as the ID.
     */
    @Override
    public void send(ByteBuffer data) {
        final Integer id = Integer.valueOf(data.getShort(data.position()) & 0xFFFF);
        final UdpEndpoint socket;
        try {
            socket = connect(new QueryHandler(id.intValue()));
        } catch (IOException e) {
            handler.onError(e);
            return;
        }
        UdpEndpoint previous = queries.put(id, socket);
        if (previous != null) {
            previous.close();
        }
        socket.scheduleTimer(SOCKET_LIFETIME_MS, new Runnable() {
            @Override
            public void run() {
                queries.remove(id, socket);
                socket.close();
            }
        });
        socket.send(data);
    }

    /** Receives on one query's socket, which closes once it is answered. */
    private class QueryHandler extends UdpProtocolHandler {

        private final int id;

        QueryHandler(int id) {
            super(UdpDnsClientTransport.this.handler);
            this.id = id;
        }

        @Override
        public void receive(ByteBuffer data) {
            if (data.remaining() < 2 || (data.getShort(data.position()) & 0xFFFF) != id) {
                return;
            }
            super.receive(data);
            UdpEndpoint socket = queries.remove(Integer.valueOf(id));
            if (socket != null) {
                socket.close();
            }
        }
    }

    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return endpoint.scheduleTimer(delayMs, callback);
    }

    @Override
    public void close() {
        for (UdpEndpoint socket : queries.values()) {
            socket.close();
        }
        queries.clear();
        if (endpoint != null) {
            endpoint.close();
        }
    }

    /**
     * Adapts the Gumdrop {@link ProtocolHandler} callbacks to
     * {@link DnsClientTransportHandler}.
     */
    private static class UdpProtocolHandler implements ProtocolHandler {

        private final DnsClientTransportHandler handler;

        UdpProtocolHandler(DnsClientTransportHandler handler) {
            this.handler = handler;
        }

        @Override
        public void connected(Endpoint ep) {
        }

        @Override
        public void receive(ByteBuffer data) {
            handler.onReceive(data);
        }

        @Override
        public void disconnected() {
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void error(Exception cause) {
            handler.onError(cause);
        }
    }

}
