/*
 * SOCKSClientHandlerTest.java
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

package org.bluezoo.gumdrop.socks.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;

import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Unit tests for {@link SocksClientHandler}'s CONNECT, BIND, and UDP
 * ASSOCIATE handshake logic, driven directly against a {@link
 * StubEndpoint} rather than a real socket.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SOCKSClientHandlerTest {

    private StubEndpoint endpoint;
    private RecordingInnerHandler innerHandler;
    private RecordingBindListener bindListener;
    private RecordingUDPAssociateListener udpListener;

    @Before
    public void setUp() {
        endpoint = new StubEndpoint();
        innerHandler = new RecordingInnerHandler();
        bindListener = new RecordingBindListener();
        udpListener = new RecordingUDPAssociateListener();
    }

    // -- CONNECT (regression coverage for the shared reply parser) --

    @Test
    public void testConnectSocks5NoAuthSuccess() {
        SocksClientHandler handler = new SocksClientHandler(
                "example.com", 80, new SocksClientConfig(), innerHandler);
        handler.connected(endpoint);

        handler.receive(methodSelection((byte) 0x00));
        handler.receive(socks5Reply((byte) 0x00, "10.0.0.1", 1234));

        assertSame(endpoint, innerHandler.connectedEndpoint);
        assertNull(innerHandler.error);
    }

    @Test
    public void testConnectSocks4Success() {
        SocksClientConfig config = new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4);
        SocksClientHandler handler = new SocksClientHandler("192.168.0.5", 25, config, innerHandler);
        handler.connected(endpoint);

        handler.receive(socks4Reply((byte) 0x5a, "192.168.0.5", 25));

        assertSame(endpoint, innerHandler.connectedEndpoint);
        assertNull(innerHandler.error);
    }

    // -- BIND, SOCKS5 --

    @Test
    public void testBindSocks5FullSequence() {
        SocksClientHandler handler = new SocksClientHandler(
                "ftp.example.com", 21, new SocksClientConfig(), bindListener, innerHandler);
        handler.connected(endpoint);

        handler.receive(methodSelection((byte) 0x00));
        // First reply: proxy reports its own listening address.
        handler.receive(socks5Reply((byte) 0x00, "203.0.113.9", 40000));
        assertEquals(new InetSocketAddress("203.0.113.9", 40000), bindListener.boundAddress);
        assertNull(innerHandler.connectedEndpoint);

        // Second reply: a peer has connected.
        handler.receive(socks5Reply((byte) 0x00, "198.51.100.7", 55555));
        assertSame(endpoint, innerHandler.connectedEndpoint);
        assertNull(innerHandler.error);
    }

    @Test
    public void testBindSocks5Reply1Rejected() {
        SocksClientHandler handler = new SocksClientHandler(
                "ftp.example.com", 21, new SocksClientConfig(), bindListener, innerHandler);
        handler.connected(endpoint);

        handler.receive(methodSelection((byte) 0x00));
        handler.receive(socks5Reply((byte) 0x02, "0.0.0.0", 0)); // 0x02 = not allowed

        assertNull(bindListener.boundAddress);
        assertNotNull(innerHandler.error);
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void testBindSocks5Reply2Rejected() {
        SocksClientHandler handler = new SocksClientHandler(
                "ftp.example.com", 21, new SocksClientConfig(), bindListener, innerHandler);
        handler.connected(endpoint);

        handler.receive(methodSelection((byte) 0x00));
        handler.receive(socks5Reply((byte) 0x00, "203.0.113.9", 40000));
        assertNotNull(bindListener.boundAddress);

        handler.receive(socks5Reply((byte) 0x05, "0.0.0.0", 0)); // 0x05 = connection refused
        assertNull(innerHandler.connectedEndpoint);
        assertNotNull(innerHandler.error);
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void testBindReply1SplitAcrossReads() {
        SocksClientHandler handler = new SocksClientHandler(
                "ftp.example.com", 21, new SocksClientConfig(), bindListener, innerHandler);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));

        ByteBuffer full = socks5Reply((byte) 0x00, "203.0.113.9", 40000);
        byte[] all = new byte[full.remaining()];
        full.get(all);

        // Split into two reads: nothing should fire until the whole reply is in.
        handler.receive(ByteBuffer.wrap(all, 0, 5));
        assertNull(bindListener.boundAddress);
        handler.receive(ByteBuffer.wrap(all, 5, all.length - 5));
        assertEquals(new InetSocketAddress("203.0.113.9", 40000), bindListener.boundAddress);
    }

    // -- BIND, SOCKS4 --

    @Test
    public void testBindSocks5Reply1DomainNameParsedCorrectly() {
        SocksClientHandler handler = new SocksClientHandler(
                "ftp.example.com", 21, new SocksClientConfig(), bindListener, innerHandler);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));

        handler.receive(socks5ReplyDomainName((byte) 0x00, "proxy-external.example.com", 40000));

        assertEquals(InetSocketAddress.createUnresolved("proxy-external.example.com", 40000),
                bindListener.boundAddress);
    }

    @Test
    public void testBindSocks4FullSequence() {
        SocksClientConfig config = new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4);
        SocksClientHandler handler = new SocksClientHandler(
                "10.0.0.1", 21, config, bindListener, innerHandler);
        handler.connected(endpoint);

        handler.receive(socks4Reply((byte) 0x5a, "203.0.113.9", 40000));
        assertEquals(new InetSocketAddress("203.0.113.9", 40000), bindListener.boundAddress);
        assertNull(innerHandler.connectedEndpoint);

        handler.receive(socks4Reply((byte) 0x5a, "198.51.100.7", 55555));
        assertSame(endpoint, innerHandler.connectedEndpoint);
    }

    @Test
    public void testBindSocks4Reply1Rejected() {
        SocksClientConfig config = new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4);
        SocksClientHandler handler = new SocksClientHandler(
                "10.0.0.1", 21, config, bindListener, innerHandler);
        handler.connected(endpoint);

        handler.receive(socks4Reply((byte) 0x5b, "0.0.0.0", 0)); // 0x5b = rejected

        assertNull(bindListener.boundAddress);
        assertNotNull(innerHandler.error);
        assertFalse(endpoint.isOpen());
    }

    // -- Constructor validation --

    @Test
    public void testBindConstructorRejectsNullHost() {
        try {
            new SocksClientHandler(null, 21, new SocksClientConfig(), bindListener, innerHandler);
            fail("expected NullPointerException");
        } catch (NullPointerException expected) {
        }
    }

    @Test
    public void testBindConstructorRejectsNullBindListener() {
        try {
            new SocksClientHandler("ftp.example.com", 21, new SocksClientConfig(), null, innerHandler);
            fail("expected NullPointerException");
        } catch (NullPointerException expected) {
        }
    }

    @Test
    public void testBindConstructorRejectsNullInnerHandler() {
        try {
            new SocksClientHandler("ftp.example.com", 21, new SocksClientConfig(), bindListener, null);
            fail("expected NullPointerException");
        } catch (NullPointerException expected) {
        }
    }

    @Test
    public void testUDPAssociateConstructorRejectsNullFactory() {
        try {
            new SocksClientHandler(new SocksClientConfig(), null, udpListener);
            fail("expected NullPointerException");
        } catch (NullPointerException expected) {
        }
    }

    @Test
    public void testUDPAssociateConstructorRejectsNullListener() {
        try {
            new SocksClientHandler(new SocksClientConfig(), new org.bluezoo.gumdrop.UdpTransportFactory(), null);
            fail("expected NullPointerException");
        } catch (NullPointerException expected) {
        }
    }

    // -- UDP ASSOCIATE (request/reply handling that doesn't require a real UDP socket) --

    @Test
    public void testUDPAssociateRequestBytes() {
        SocksClientHandler handler = new SocksClientHandler(
                new SocksClientConfig(), new org.bluezoo.gumdrop.UdpTransportFactory(), udpListener);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));

        byte[] sent = endpoint.getLastSent();
        // VER(5) CMD(3=UDP ASSOCIATE) RSV(0) ATYP(1=IPv4) 0.0.0.0 PORT(0)
        assertArrayEquals(new byte[] {
                0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0
        }, sent);
    }

    @Test
    public void testUDPAssociateReplyRejected() {
        SocksClientHandler handler = new SocksClientHandler(
                new SocksClientConfig(), new org.bluezoo.gumdrop.UdpTransportFactory(), udpListener);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));

        handler.receive(socks5Reply((byte) 0x02, "0.0.0.0", 0)); // 0x02 = not allowed

        assertNotNull(udpListener.error);
        assertNull(udpListener.associatedAddress);
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void testUDPAssociateReplyUnresolvedDomainNameRejected() {
        SocksClientHandler handler = new SocksClientHandler(
                new SocksClientConfig(), new org.bluezoo.gumdrop.UdpTransportFactory(), udpListener);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));

        handler.receive(socks5ReplyDomainName((byte) 0x00, "relay.example.com", 1234));

        assertNotNull(udpListener.error);
        assertNull(udpListener.associatedAddress);
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void testUDPAssociateConstructorRejectsSocks4() {
        SocksClientConfig config = new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4);
        try {
            new SocksClientHandler(config, new org.bluezoo.gumdrop.UdpTransportFactory(), udpListener);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected: RFC 1928 section 7 has no SOCKS4 equivalent
        }
    }

    @Test
    public void testSendDatagramBeforeAssociationThrows() {
        SocksClientHandler handler = new SocksClientHandler(
                new SocksClientConfig(), new org.bluezoo.gumdrop.UdpTransportFactory(), udpListener);
        try {
            handler.sendDatagram(InetSocketAddress.createUnresolved("example.com", 53), ByteBuffer.allocate(4));
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // expected: association not yet established
        }
    }

    // -- Wire helpers --

    private ByteBuffer methodSelection(byte method) {
        return ByteBuffer.wrap(new byte[] { 0x05, method });
    }

    private ByteBuffer socks4Reply(byte cd, String ip, int port) {
        try {
            ByteBuffer buf = ByteBuffer.allocate(8);
            buf.put((byte) 0x00);
            buf.put(cd);
            buf.putShort((short) port);
            buf.put(java.net.InetAddress.getByName(ip).getAddress());
            buf.flip();
            return buf;
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private ByteBuffer socks5Reply(byte rep, String ip, int port) {
        try {
            byte[] addr = java.net.InetAddress.getByName(ip).getAddress();
            ByteBuffer buf = ByteBuffer.allocate(6 + addr.length);
            buf.put((byte) 0x05);
            buf.put(rep);
            buf.put((byte) 0x00);
            buf.put((byte) 0x01); // ATYP IPv4
            buf.put(addr);
            buf.putShort((short) port);
            buf.flip();
            return buf;
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private ByteBuffer socks5ReplyDomainName(byte rep, String host, int port) {
        byte[] hostBytes = host.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        ByteBuffer buf = ByteBuffer.allocate(7 + hostBytes.length);
        buf.put((byte) 0x05);
        buf.put(rep);
        buf.put((byte) 0x00);
        buf.put((byte) 0x03); // ATYP DOMAINNAME
        buf.put((byte) hostBytes.length);
        buf.put(hostBytes);
        buf.putShort((short) port);
        buf.flip();
        return buf;
    }

    // -- Test doubles --

    private static class RecordingInnerHandler implements ProtocolHandler {
        Endpoint connectedEndpoint;
        Exception error;
        final List<ByteBuffer> received = new ArrayList<>();

        @Override
        public void connected(Endpoint endpoint) {
            this.connectedEndpoint = endpoint;
        }

        @Override
        public void receive(ByteBuffer data) {
            received.add(data);
        }

        @Override
        public void disconnected() {
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void error(Exception cause) {
            this.error = cause;
        }
    }

    private static class RecordingBindListener implements SocksClientHandler.BindListener {
        InetSocketAddress boundAddress;

        @Override
        public void bound(InetSocketAddress boundAddress) {
            this.boundAddress = boundAddress;
        }
    }

    private static class RecordingUDPAssociateListener implements SocksClientHandler.UdpAssociateListener {
        InetSocketAddress associatedAddress;
        Exception error;
        final List<ByteBuffer> received = new ArrayList<>();

        @Override
        public void associated(InetSocketAddress relayAddress) {
            this.associatedAddress = relayAddress;
        }

        @Override
        public void receive(InetSocketAddress source, ByteBuffer payload) {
            received.add(payload);
        }

        @Override
        public void error(Exception cause) {
            this.error = cause;
        }
    }

    // -- Fields the protocol cannot carry --

    private void assertRefused(SocksClientHandler handler) {
        handler.connected(endpoint);
        assertNotNull("accepted", innerHandler.error);
        assertFalse(endpoint.isOpen());
    }

    private static String longText() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            s.append('a');
        }
        return s.toString();
    }

    @Test
    public void aHostNameTooLongForSocks5IsRefused() {
        assertRefused(new SocksClientHandler(longText(), 80, new SocksClientConfig(), innerHandler));
    }

    @Test
    public void credentialsTooLongForSocks5AreRefused() {
        assertRefused(new SocksClientHandler("example.com", 80,
                new SocksClientConfig().username(longText()).password("p"), innerHandler));
        innerHandler.error = null;
        endpoint = new StubEndpoint();
        assertRefused(new SocksClientHandler("example.com", 80,
                new SocksClientConfig().username("u").password(longText()), innerHandler));
    }

    @Test
    public void aNulInASocks4FieldIsRefused() {
        SocksClientConfig socks4 = new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4);
        assertRefused(new SocksClientHandler("example\0.com", 80, socks4, innerHandler));
        innerHandler.error = null;
        endpoint = new StubEndpoint();
        assertRefused(new SocksClientHandler("192.0.2.1", 80,
                new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4)
                        .username("u\0x"), innerHandler));
    }


    // -- Names are the proxy's to resolve --

    @Test
    public void aHostNameGoesToASocks5ProxyUnresolved() {
        SocksClientHandler handler = new SocksClientHandler(
                "localhost", 80, new SocksClientConfig(), innerHandler);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));
        byte[] request = endpoint.getLastSent();
        assertEquals("address type", 3, request[3]);
        assertEquals("localhost", new String(request, 5, request[4],
                java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    public void aHostNameGoesToASocks4ProxyUnresolved() {
        SocksClientHandler handler = new SocksClientHandler("localhost", 80,
                new SocksClientConfig().version(SocksClientConfig.Version.SOCKS4), innerHandler);
        handler.connected(endpoint);
        byte[] request = endpoint.getLastSent();
        assertEquals("SOCKS4a sends 0.0.0.1", 0, request[4]);
        assertEquals("SOCKS4a sends 0.0.0.1", 1, request[7]);
    }


    // -- TLS to the proxy is not TLS to the destination --

    private Endpoint tunnelOver(boolean secureProxy) {
        endpoint.secure = secureProxy;
        SocksClientHandler handler = new SocksClientHandler(
                "example.com", 25, new SocksClientConfig(), innerHandler);
        handler.connected(endpoint);
        handler.receive(methodSelection((byte) 0x00));
        handler.receive(socks5Reply((byte) 0x00, "203.0.113.9", 40000));
        return innerHandler.connectedEndpoint;
    }

    @Test
    public void aTunnelThroughATlsProxyIsNotSecure() {
        Endpoint tunnel = tunnelOver(true);
        org.junit.Assert.assertFalse(tunnel.isSecure());
        org.junit.Assert.assertSame(org.bluezoo.gumdrop.NullSecurityInfo.INSTANCE,
                tunnel.getSecurityInfo());
        tunnel.send(ByteBuffer.wrap(new byte[] {9}));
        org.junit.Assert.assertArrayEquals(new byte[] {9}, endpoint.getLastSent());
        tunnel.close();
        org.junit.Assert.assertFalse(endpoint.isOpen());
    }

    @Test
    public void aTunnelThroughAPlainProxyKeepsTheEndpoint() {
        org.junit.Assert.assertSame(endpoint, tunnelOver(false));
    }

}
