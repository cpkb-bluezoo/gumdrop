/*
 * SocksTunnelEndpoint.java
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

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.NullSecurityInfo;
import org.bluezoo.gumdrop.ProxyTlvs;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;

/**
 * A tunnel through a proxy that is itself reached over TLS. It is the
 * connection underneath in every respect but one: it does not call itself
 * secure, because the protection ends at the proxy and the far end of the
 * tunnel is reached in the clear.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class SocksTunnelEndpoint implements Endpoint {

    private final Endpoint proxy;

    SocksTunnelEndpoint(Endpoint proxy) {
        this.proxy = proxy;
    }

    @Override
    public boolean isSecure() {
        return false;
    }

    @Override
    public SecurityInfo getSecurityInfo() {
        return NullSecurityInfo.INSTANCE;
    }

    @Override
    public void startTLS() throws IOException {
        proxy.startTLS(); // refused: the connection to the proxy has TLS already
    }

    @Override
    public void send(ByteBuffer data) {
        proxy.send(data);
    }

    @Override
    public boolean sendDatagram(ByteBuffer data) {
        return proxy.sendDatagram(data);
    }

    @Override
    public boolean isOpen() {
        return proxy.isOpen();
    }

    @Override
    public boolean isClosing() {
        return proxy.isClosing();
    }

    @Override
    public void close() {
        proxy.close();
    }

    @Override
    public void closeWhenOutboundIdle() {
        proxy.closeWhenOutboundIdle();
    }

    @Override
    public void abort() {
        proxy.abort();
    }

    @Override
    public SocketAddress getLocalAddress() {
        return proxy.getLocalAddress();
    }

    @Override
    public SocketAddress getRemoteAddress() {
        return proxy.getRemoteAddress();
    }

    @Override
    public SocketAddress getTransportPeerAddress() {
        return proxy.getTransportPeerAddress();
    }

    @Override
    public ProxyTlvs getProxyTlvs() {
        return proxy.getProxyTlvs();
    }

    @Override
    public void pauseRead() {
        proxy.pauseRead();
    }

    @Override
    public void resumeRead() {
        proxy.resumeRead();
    }

    @Override
    public void onWriteReady(Runnable callback) {
        proxy.onWriteReady(callback);
    }

    @Override
    public int pendingWriteBytes() {
        return proxy.pendingWriteBytes();
    }

    @Override
    public long writtenBytes() {
        return proxy.writtenBytes();
    }

    @Override
    public SelectorLoop getSelectorLoop() {
        return proxy.getSelectorLoop();
    }

    @Override
    public void execute(Runnable task) {
        proxy.execute(task);
    }

    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return proxy.scheduleTimer(delayMs, callback);
    }

    @Override
    public void setIdleTimeout(long timeoutMs, IdleHandler handler) {
        proxy.setIdleTimeout(timeoutMs, handler);
    }

    @Override
    public void touchIdle() {
        proxy.touchIdle();
    }

    @Override
    public Trace getTrace() {
        return proxy.getTrace();
    }

    @Override
    public void setTrace(Trace trace) {
        proxy.setTrace(trace);
    }

    @Override
    public TelemetryConfig getTelemetryConfig() {
        return proxy.getTelemetryConfig();
    }
}
