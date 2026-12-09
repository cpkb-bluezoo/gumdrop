/*
 * BinaryRecordingEndpoint.java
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

package org.bluezoo.gumdrop.testsupport;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Test {@link Endpoint} that records outbound writes as raw byte arrays,
 * for binary protocols (MQTT, WebSocket, gRPC framing) where the
 * line-oriented {@link RecordingStubEndpoint} is unsuitable. Timers are
 * captured rather than run, so tests fire them explicitly with
 * {@link #fireTimers()}. All callbacks run inline on the calling thread.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class BinaryRecordingEndpoint implements Endpoint {

    /** A timer scheduled through {@link #scheduleTimer}. */
    public static final class StubTimer implements TimerHandle {
        private final Runnable callback;
        private final long delayMs;
        private boolean cancelled;

        StubTimer(long delayMs, Runnable callback) {
            this.delayMs = delayMs;
            this.callback = callback;
        }

        public long getDelayMs() {
            return delayMs;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

    private final List<byte[]> writes = new ArrayList<byte[]>();
    private final List<StubTimer> timers = new ArrayList<StubTimer>();
    private SelectorLoop selectorLoop;
    private boolean open = true;
    private boolean secure;
    private int closeCount;
    private int writesAfterClose;
    private boolean startTlsCalled;

    /** When set, returned from {@link #getSelectorLoop()} (e.g. {@link InlineSelectorLoop}). */
    public void setSelectorLoop(SelectorLoop selectorLoop) {
        this.selectorLoop = selectorLoop;
    }

    public void setSecure(boolean secure) {
        this.secure = secure;
    }

    private SecurityInfo securityInfo;

    /** The TLS session details this endpoint reports when secure. */
    public void setSecurityInfo(SecurityInfo securityInfo) {
        this.securityInfo = securityInfo;
    }

    /** Returns each write as a separate array, in send order. */
    public List<byte[]> getWrites() {
        return new ArrayList<byte[]>(writes);
    }

    /** Returns all writes concatenated. */
    public byte[] getAllBytes() {
        int total = 0;
        for (byte[] w : writes) {
            total += w.length;
        }
        byte[] all = new byte[total];
        int pos = 0;
        for (byte[] w : writes) {
            System.arraycopy(w, 0, all, pos, w.length);
            pos += w.length;
        }
        return all;
    }

    public void clearWrites() {
        writes.clear();
    }

    public int getCloseCount() {
        return closeCount;
    }

    public boolean isStartTlsCalled() {
        return startTlsCalled;
    }

    public List<StubTimer> getTimers() {
        return new ArrayList<StubTimer>(timers);
    }

    /** Runs every timer that has not been cancelled. */
    public void fireTimers() {
        List<StubTimer> snapshot = new ArrayList<StubTimer>(timers);
        for (StubTimer t : snapshot) {
            if (!t.cancelled) {
                t.callback.run();
            }
        }
    }

    @Override
    public void send(ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        writes.add(bytes);
        if (!open && bytes.length > 0) {
            writesAfterClose++;
        }
    }

    /**
     * The number of non-empty writes made after {@link #close()}. A TLS
     * endpoint cannot send them: its outbound side is already closed.
     */
    public int getWritesAfterClose() {
        return writesAfterClose;
    }

    private Trace trace;
    private TelemetryConfig telemetryConfig;

    @Override public boolean isOpen() { return open; }
    @Override public boolean isClosing() { return false; }
    @Override public void close() { open = false; closeCount++; }
    @Override public SocketAddress getLocalAddress() {
        return new InetSocketAddress("127.0.0.1", 0);
    }
    @Override public SocketAddress getRemoteAddress() {
        return new InetSocketAddress("127.0.0.1", 54321);
    }
    @Override public boolean isSecure() { return secure; }
    @Override public SecurityInfo getSecurityInfo() { return securityInfo; }
    @Override public void startTLS() { startTlsCalled = true; }
    @Override public SelectorLoop getSelectorLoop() { return selectorLoop; }
    @Override public void execute(Runnable task) { task.run(); }

    private long idleTimeoutMs;
    private Endpoint.IdleHandler idleHandler;

    @Override
    public void setIdleTimeout(long timeoutMs, Endpoint.IdleHandler handler) {
        this.idleTimeoutMs = timeoutMs;
        this.idleHandler = handler;
    }

    /** The idle timeout the protocol set, or 0. */
    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    /**
     * Runs out the idle timeout, as the real endpoint does when the whole of
     * it has passed with no activity: nothing happens if the protocol says
     * the connection is busy, and otherwise it is closed, or the protocol's
     * own goodbye runs.
     */
    public void expireIdle() {
        if (idleTimeoutMs <= 0) {
            return;
        }
        if (idleHandler == null) {
            close();
        } else if (!idleHandler.isBusy()) {
            idleHandler.idleExpired();
        }
    }
    @Override public TimerHandle scheduleTimer(long delayMs, Runnable cb) {
        StubTimer t = new StubTimer(delayMs, cb);
        timers.add(t);
        return t;
    }
    @Override public Trace getTrace() { return trace; }
    @Override public void setTrace(Trace trace) { this.trace = trace; }
    @Override public TelemetryConfig getTelemetryConfig() {
        return telemetryConfig != null ? telemetryConfig : StubTelemetry.CONFIG;
    }

    /**
     * Gives this endpoint a telemetry configuration; telemetry is reported
     * as enabled when it has tracing switched on. Default: none.
     *
     * @param config the configuration, or null for none
     */
    public void setTelemetryConfig(TelemetryConfig config) {
        this.telemetryConfig = config;
    }
    @Override public void pauseRead() { readPaused = true; pauseReadCount++; }
    @Override public void resumeRead() { readPaused = false; resumeReadCount++; }

    private boolean readPaused;
    private int pauseReadCount;
    private int resumeReadCount;

    /** Whether reading is currently paused. */
    public boolean isReadPaused() {
        return readPaused;
    }

    /** How many times reading was paused. */
    public int getPauseReadCount() {
        return pauseReadCount;
    }

    /** How many times reading was resumed. */
    public int getResumeReadCount() {
        return resumeReadCount;
    }
    @Override public void onWriteReady(Runnable callback) {
        if (callback != null) {
            callback.run();
        }
    }

    private volatile int pendingWriteBytes;

    /**
     * Sets the number of unsent bytes this endpoint reports holding.
     *
     * @param pendingWriteBytes the value {@link #pendingWriteBytes()} returns
     */
    public void setPendingWriteBytes(int pendingWriteBytes) {
        this.pendingWriteBytes = pendingWriteBytes;
    }

    private volatile long writtenBytes;

    /**
     * @param writtenBytes the value {@link #writtenBytes()} returns
     */
    public void setWrittenBytes(long writtenBytes) {
        this.writtenBytes = writtenBytes;
    }

    @Override public long writtenBytes() {
        return writtenBytes;
    }

    @Override public int pendingWriteBytes() {
        return pendingWriteBytes;
    }
}
